package com.melonhu.indexrecord.reading

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.identity
import java.io.File

internal data class CollectionEntry(
    val key:ShelfKey, val title:String, val author:String, val starred:Boolean=false,
    val later:Boolean=false, val tags:List<String> = emptyList(), val modified:Long=0,
    val pending:Map<String,Long> = emptyMap(),
    // An offline edit describes additions/removals relative to what the user saw.
    // Keep that baseline until the NAS returns a receipt for this version.
    val tagBase:List<String>? = null
) {
    val active get()=starred || later || tags.isNotEmpty()

    fun json() = JsonObject().apply {
        addProperty("platform",key.identity.platform)
        addProperty("platformId",key.identity.contentId)
        addProperty("title",title)
        addProperty("author",author)
        addProperty("starred",starred)
        addProperty("later",later)
        add("tags",JsonArray().also { arr-> tags.forEach { arr.add(it) } })
        addProperty("modified",modified)
        add("pending",JsonObject().apply { pending.forEach { (k,t)->addProperty(k,t) } })
        tagBase?.let { base -> add("tagBase",JsonArray().apply { base.forEach { add(it) } }) }
    }

    fun request(field:String) = json().let { all ->
        JsonObject().apply {
            add("platform",all["platform"])
            add("platformId",all["platformId"])
            addProperty("changedAt",pending.getValue(field))
            add(field,all[field])
        }
    }

    companion object {
        const val STAR = "starred"
        const val LATER = "later"
        const val TAGS = "tags"

        fun local(archive:String, r:RecordContent)=CollectionEntry(
            ShelfKey(archive,r.identity),
            r.title.trim().ifBlank {r.content.take(300).replace(Regex("<[^>]*>"),"").trim()}
                .ifBlank {r.authorName}.take(180),r.authorName.take(90)
        )

        fun parse(archive:String, obj:JsonObject, cached:Boolean=false):CollectionEntry {
            fun text(k:String)=obj[k]?.takeIf{it.isJsonPrimitive}?.asString.orEmpty()
            val key=RecordIdentity.of(text("platform"),text("platformId"))
            require(key.platform.isNotEmpty() && key.contentId.isNotEmpty())
            val pending=if(cached)obj.getAsJsonObject("pending").entrySet().associate { it.key to it.value.asLong }
                else emptyMap()
            val time=if(cached)obj["modified"].asLong else
                listOf("starredAt","laterAt","tagsAt").maxOf { obj[it]?.asLong?:0L }.takeIf {it>0}?:obj["captureTime"]?.asLong?:0L
            return CollectionEntry(ShelfKey(archive,key),text("title").ifBlank {text("excerpt")}.take(180),
                text("author").take(90),obj[STAR].asBoolean,obj[LATER].asBoolean,
                obj.getAsJsonArray(TAGS).map { it.asString },time,pending,
                if(cached)obj.getAsJsonArray("tagBase")?.map { it.asString } else null)
        }

        fun labels(value:String, existing:List<String> = emptyList()):List<String> =
            value.lineSequence().flatMap { line ->
                // The Web editor also accepts commas inside a single tag.
                if(line.trim() in existing) sequenceOf(line) else line.splitToSequence(',', '，')
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

        fun mergeTags(base:List<String>, edited:List<String>, latest:List<String>):List<String> {
            if (base == latest) return edited
            val removed = base.toSet() - edited.toSet()
            return (latest.filterNot { it in removed } + edited.filterNot { it in base }).distinct()
        }
    }
}

/** A row carries only a short display title and independent, durable edits, never the original body. */
internal class CollectionStore(file:File):AutoCloseable {
    private val db=BundledSQLiteDriver().open(file.also { it.parentFile?.mkdirs() }.path)
    init{
        execute("PRAGMA journal_mode=WAL")
        execute("PRAGMA synchronous=FULL")
        execute("""CREATE TABLE IF NOT EXISTS saved(
            archive TEXT, platform TEXT, key TEXT, data TEXT NOT NULL, modified INTEGER NOT NULL,
            dirty INTEGER NOT NULL, PRIMARY KEY(archive,platform,key)) WITHOUT ROWID""")
        execute("CREATE INDEX IF NOT EXISTS change_order ON saved(archive,dirty,modified)")
    }
    private fun execute(q:String) {db.prepare(q).use{it.step()}}
    private fun decode(archive:String,data:String)=CollectionEntry.parse(archive,JsonParser.parseString(data).asJsonObject,true)

    @Synchronized fun item(k:ShelfKey):CollectionEntry? =
        db.prepare("SELECT data FROM saved WHERE archive=? AND platform=? AND key=?").use {
            it.bindText(1,k.archive);it.bindText(2,k.identity.platform);it.bindText(3,k.identity.contentId)
            if(it.step())decode(k.archive,it.getText(0))else null
        }

    private fun store(s:CollectionEntry) {
        val remove=!s.active && s.pending.isEmpty()
        val sql=if(remove)"DELETE FROM saved WHERE archive=? AND platform=? AND key=?"
            else "INSERT OR REPLACE INTO saved VALUES(?,?,?,?,?,?)"
        db.prepare(sql).use {
            it.bindText(1,s.key.archive);it.bindText(2,s.key.identity.platform);it.bindText(3,s.key.identity.contentId)
            if(!remove) {
                it.bindText(4,s.json().toString());it.bindLong(5,s.modified)
                it.bindInt(6,if(s.pending.isEmpty())0 else 1)
            }
            it.step()
        }
    }

    @Synchronized fun edit(initial:CollectionEntry,field:String,tags:List<String>?=null,
                           now:Long=System.currentTimeMillis(),selected:Boolean?=null): CollectionEntry {
        require(initial.key.archive.isNotBlank())
        val old=item(initial.key)?:initial.copy(starred=false,later=false,tags=emptyList(),pending=emptyMap(),tagBase=null)
        val local=initial.key.archive==DEVICE_SHELF
        val next=when(field){
            CollectionEntry.STAR->old.copy(starred=selected ?: !old.starred)
            CollectionEntry.LATER->old.copy(later=selected ?: !old.later)
            CollectionEntry.TAGS->old.copy(
                tags=CollectionEntry.mergeTags(initial.tags,requireNotNull(tags),old.tags),
                tagBase=if(local)null else old.tagBase ?: old.tags
            )
            else->error("Invalid field")
        }
        if (next.starred==old.starred && next.later==old.later && next.tags==old.tags) return old
        val stamp=maxOf(now,old.modified+1)
        return next.copy(modified=stamp,pending=if(local) emptyMap()
            else old.pending+(field to stamp)).also { store(it) }
    }

    /** A response may acknowledge only the field and edit version actually sent. */
    @Synchronized fun reconcile(remote:CollectionEntry,sent:Pair<String,Long>?=null) {
        val old=item(remote.key)
        if(old==null) { if(sent==null)store(remote);return }
        val dirty=if(sent!=null && old.pending[sent.first]==sent.second) old.pending-sent.first else old.pending
        if(sent==null && dirty.isEmpty() && remote.modified<old.modified)return
        val editingTags=CollectionEntry.TAGS in dirty
        val tags = when {
            !editingTags -> remote.tags
            // A's receipt arrived after the user had already replaced A with B.
            // A is not an independent remote addition.
            sent?.first==CollectionEntry.TAGS -> old.tags
            else -> CollectionEntry.mergeTags(old.tagBase.orEmpty(),old.tags,remote.tags)
        }
        store(remote.copy(
            starred=if(CollectionEntry.STAR in dirty)old.starred else remote.starred,
            later=if(CollectionEntry.LATER in dirty)old.later else remote.later,
            tags=tags,
            tagBase=if(editingTags) remote.tags else null,
            modified=if(dirty.isEmpty())remote.modified else maxOf(old.modified,remote.modified),
            pending=dirty
        ))
    }

    @Synchronized fun entries(archive:String,dirty:Boolean=false):List<CollectionEntry> {
        val clause=if(dirty)" AND dirty=1" else ""
        return db.prepare("SELECT data FROM saved WHERE archive=?"+clause+" ORDER BY modified DESC").use {
            it.bindText(1,archive)
            buildList {while(it.step())add(decode(archive,it.getText(0)))}
        }
    }

    @Synchronized fun reconcileAll(archive:String,rows:List<CollectionEntry>,started:Long) {
        require(archive.isNotBlank() && archive!=DEVICE_SHELF && rows.all { it.key.archive==archive })
        val keys=rows.mapTo(hashSetOf()){it.key}
        check(keys.size == rows.size) { "收藏列表分页发生变化，请重新加载" }
        execute("BEGIN IMMEDIATE")
        try {
            for (s in entries(archive)) {
                if(s.pending.isEmpty() && s.modified<started && s.key !in keys)
                    store(s.copy(starred=false,later=false,tags=emptyList()))
            }
            rows.forEach { reconcile(it) }
            execute("COMMIT")
        }catch(t:Throwable){execute("ROLLBACK");throw t}
    }

    @Synchronized fun removeDeviceEntry(key:ShelfKey) {
        require(key.archive==DEVICE_SHELF)
        val old=item(key) ?: return
        store(old.copy(starred=false,later=false,tags=emptyList(),pending=emptyMap(),tagBase=null))
    }
    override fun close()=db.close()
}
