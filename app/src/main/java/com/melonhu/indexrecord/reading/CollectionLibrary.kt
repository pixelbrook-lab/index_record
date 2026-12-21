package com.melonhu.indexrecord.reading

import android.content.Context
import com.google.gson.JsonObject
import com.melonhu.indexrecord.nas.NasReadingTransport
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.SearchHttpFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal object CollectionLibrary {
    private lateinit var app: Context
    private val db by lazy { CollectionStore(File(app.noBackupFilesDir,"reading/saved.sqlite")) }
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val refreshLock=Mutex()
    private val wake=Channel<Unit>(Channel.CONFLATED)
    private val counter=MutableStateFlow(0L)
    val revision=counter.asStateFlow()
    private val _failure=MutableStateFlow<String?>(null)
    val failure=_failure.asStateFlow()

    fun init(context:Context) {
        app=context.applicationContext
        scope.launch {
            ReadingLibrary.access.collectLatest { active->
                _failure.value=null
                if(active.connected)onConnected()
            }
        }
        scope.launch {
            var scheduled:Job?=null
            var backoff=20_000L
            for(unit in wake){
                scheduled?.cancel()
                delay(300)
                val target=ReadingLibrary.access.value
                if(!target.connected || !ReadingLibrary.canSendNow())continue
                val failed=attempt(target) { flush(target) }!=true
                if(failed) {
                    val wait=backoff
                    scheduled=scope.launch {
                        delay(wait)
                        if(ReadingLibrary.access.value==target)onConnected()
                    }
                    backoff=(backoff*2).coerceAtMost(900_000L)
                } else backoff=20_000L
            }
        }
    }

    fun onConnected(){wake.trySend(Unit)}
    private fun changed()=counter.update{it+1}

    private suspend fun <T> attempt(target:ShelfAccess,block:suspend ()->T):T? {
        if(!target.connected || ReadingLibrary.access.value!=target)return null
        return try{
            val r=refreshLock.withLock{block()}
            if(ReadingLibrary.access.value==target)_failure.value=null
            r
        }catch(e:CancellationException){throw e}
        catch(_:Exception){
            if(ReadingLibrary.access.value==target)_failure.value=target.archive
            null
        }
    }

    suspend fun uploadManually() {
        val target=ReadingLibrary.access.value
        attempt(target){ flush(target, manual=true) }
    }

    private suspend fun flush(target:ShelfAccess,manual:Boolean=false):Boolean {
        val cfg=NasSettings.current()
        var waiting=false
        for(s in db.entries(target.archive,dirty=true)){
            if(ReadingLibrary.access.value!=target)return false
            for((field,stamp) in s.pending){
                if (!manual && !ReadingLibrary.canSendNow())return false
                try {
                    val ack=NasReadingTransport.put(cfg,"collection",s.request(field),target.archive)
                    val item=CollectionEntry.parse(target.archive,ack.getAsJsonObject("item"))
                    check(item.key==s.key)
                    db.reconcile(item,field to stamp)
                    changed()
                } catch(e:SearchHttpFailure){
                    if(e.code!=404)throw e
                    // May precede a pending article upload. Keep it and continue with other records.
                    waiting=true
                    break
                }
            }
        }
        return !waiting
    }

    suspend fun read(key:ShelfKey):CollectionEntry?=withContext(Dispatchers.IO){db.item(key)}
    suspend fun rows(archive:String):List<CollectionEntry> = withContext(Dispatchers.IO){db.entries(archive).filter {it.active}}

    fun change(initial:CollectionEntry,field:String,labels:List<String>?=null){
        if(ReadingLibrary.access.value.archive!=initial.key.archive)return
        scope.launch{
            try {
                db.edit(initial,field,labels)
                changed()
                onConnected()
            } catch(_:Exception){_failure.value=initial.key.archive}
        }
    }

    suspend fun load(key:ShelfKey)=withContext(Dispatchers.IO){
        val target=ReadingLibrary.access.value
        if(key.archive!=target.archive)return@withContext
        attempt(target) {
            val data=NasReadingTransport.get(NasSettings.current(),"collection",
                mapOf("platform" to key.identity.platform,"platformId" to key.identity.contentId),target.archive)
            val obj=data["item"]?.takeIf {it.isJsonObject}?.asJsonObject?:return@attempt
            val remote=CollectionEntry.parse(target.archive,obj)
            check(remote.key==key)
            if(db.item(key)!=remote){db.reconcile(remote);changed()}
        }
    }

    suspend fun refresh()=withContext(Dispatchers.IO) {
        val target=ReadingLibrary.access.value
        attempt(target){
            val rows=mutableListOf<CollectionEntry>()
            val cfg=NasSettings.current()
            val started=System.currentTimeMillis()
            var page=0
            var expected=-1
            do {
                val result=NasReadingTransport.get(cfg,"collection/list",mapOf(
                    "scope" to "all","page" to page.toString(),"size" to "80"
                ),target.archive)
                val total=result["total"].asInt
                if(expected==-1)expected=total
                check(total==expected && result["page"].asInt==page)
                val items=result.getAsJsonArray("items")
                items.forEach { rows+=CollectionEntry.parse(target.archive,it.asJsonObject) }
                check(items.size()>0 || rows.size==total)
                page++
            }while(rows.size<expected)
            check(rows.size==expected && ReadingLibrary.access.value==target)
            db.reconcileAll(target.archive,rows,started)
            changed()
        }
        onConnected()
    }
}
