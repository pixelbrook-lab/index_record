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
    private val writes=CollectionWrites(scope)
    private val refreshLock=Mutex()
    private val wake=Channel<Unit>(Channel.CONFLATED)
    private val counter=MutableStateFlow(0L)
    val revision=counter.asStateFlow()
    private val _saveFailure=MutableStateFlow<ShelfKey?>(null)
    val saveFailure=_saveFailure.asStateFlow()

    fun init(context:Context) {
        app=context.applicationContext
        scope.launch {
            ReadingLibrary.access.collectLatest { active->
                _saveFailure.value=null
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
            refreshLock.withLock {
                if (ReadingLibrary.access.value != target) return@withLock null
                block()
            }
        }catch(e:CancellationException){throw e}
        catch(_:Exception){ null }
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
                fun allowed() = ReadingLibrary.access.value==target && (manual || ReadingLibrary.canSendNow())
                if (!allowed())return false
                try {
                    val done=syncCollectionField(db,s,field,stamp,::allowed,
                        readTags={ fetch(s.key) },
                        put={ body ->
                            val ack=NasReadingTransport.put(cfg,"collection",body,target.archive)
                            check(ack["ok"]?.asBoolean==true)
                            ack.getAsJsonObject("item")
                        }, changed=::changed)
                    if(!done)waiting=true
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

    private suspend fun fetch(key:ShelfKey):JsonObject? {
        val data=NasReadingTransport.get(NasSettings.current(),"collection",
            mapOf("platform" to key.identity.platform,"platformId" to key.identity.contentId),key.archive)
        check(data["ok"]?.asBoolean==true)
        return data["item"]?.takeIf { it.isJsonObject }?.asJsonObject
    }
    suspend fun read(key:ShelfKey):CollectionEntry?=withContext(Dispatchers.IO){db.item(key)}
    suspend fun rows(archive:String):List<CollectionEntry> = withContext(Dispatchers.IO){
        if(archive.isBlank() || archive!=ReadingLibrary.access.value.archive)return@withContext emptyList()
        val scoped=db.entries(archive).filter {it.active}
        if(archive==DEVICE_SHELF) scoped else scoped+db.entries(DEVICE_SHELF).filter {it.active}
    }

    fun editing(key:ShelfKey)=writes.busy(key)

    private fun completed(key:ShelfKey, saved:Boolean) {
        if(!saved) _saveFailure.value=key
        else _saveFailure.compareAndSet(key,null)
        changed()
        if (saved && key.archive!=DEVICE_SHELF) onConnected()
    }

    fun removeDeviceEntry(key:ShelfKey) {
        if(key.archive!=DEVICE_SHELF || !ReadingLibrary.access.value.canReadCopy(key.archive))return
        writes.enqueue(key,{ db.removeDeviceEntry(key) }) { completed(key,it) }
    }

    fun change(initial:CollectionEntry,field:String,labels:List<String>?=null,selected:Boolean?=null){
        val key=initial.key
        if(key.archive.isBlank() || ReadingLibrary.access.value.archive!=key.archive)return
        require(if(field==CollectionEntry.TAGS) labels!=null else selected!=null)
        writes.enqueue(key,{ db.edit(initial,field,labels,selected=selected) }) { completed(key,it) }
    }

    suspend fun load(key:ShelfKey):Boolean=withContext(Dispatchers.IO){
        val target=ReadingLibrary.access.value
        if(key.archive.isBlank() || key.archive!=target.archive)return@withContext false
        attempt(target) {
            val obj=fetch(key)?:return@attempt true
            val remote=CollectionEntry.parse(target.archive,obj)
            check(remote.key==key)
            if(db.item(key)!=remote){db.reconcile(remote);changed()}
            true
        }==true
    }

    suspend fun refresh():Boolean=withContext(Dispatchers.IO) {
        val target=ReadingLibrary.access.value
        val success=attempt(target){
            val rows=mutableListOf<CollectionEntry>()
            val cfg=NasSettings.current()
            val started=System.currentTimeMillis()
            var page=0
            var expected=-1
            do {
                val result=NasReadingTransport.get(cfg,"collection/list",mapOf(
                    "scope" to "all","page" to page.toString(),"size" to "80"
                ),target.archive)
                check(result["ok"]?.asBoolean==true)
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
            true
        }
        onConnected()
        success==true
    }
}
