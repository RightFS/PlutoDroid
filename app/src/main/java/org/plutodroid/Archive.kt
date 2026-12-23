package org.plutodroid

import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Docs
import org.json.JSONObject
import java.nio.ByteBuffer
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.*

enum class Recording(val title:String) {
    LOG("仅记录"), SMART("智能录制"), SIGNAL("信号触发"), ALL("连续录制")
}

data class Setup(val hz:Long,val rate:Int,val gain:Int?,val protocol:Int?,val source:String,
                 val rxMode:String?=null,val rxDb:Double?=null)
data class Entry(val id:Long,val time:Long,val setup:Setup,val input:Int,val json:String?,
                 val clip:Long,val bytes:Long,val star:Boolean,val note:String,val level:Int?)
data class History(val items:List<Entry>,val total:Long,val used:Long,val clips:Long)

// Only the query index lives in RAM. The shared folder is the sole source of truth.
class Archive(private val context:Context, private val name:String="signals") :
    SQLiteOpenHelper(context,null,null,1) {
    private val resolver=context.contentResolver
    private val files=mutableMapOf<Long,Uri>()
    private lateinit var root:Uri
    private lateinit var journal:Uri
    private var writer:FileOutputStream?=null
    private var next=1L
    val usableSpace get()=Environment.getExternalStorageDirectory().usableSpace
    val location get()=resolver.persistedUriPermissions.firstOrNull {
        it.isReadPermission && it.isWritePermission && valid(it.uri)
    }?.uri
    private fun valid(uri:Uri)=uri.authority=="com.android.externalstorage.documents" &&
        Docs.isTreeUri(uri) && Docs.getTreeDocumentId(uri).startsWith("primary:") &&
        Docs.getTreeDocumentId(uri).substringAfter(':').substringAfterLast('/')=="PlutoDroid"
    fun grant(uri:Uri) {
        require(valid(uri)) { "请在内置存储选择名为 PlutoDroid 的文件夹" }
        val old=location
        resolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if(old!=null && old!=uri) resolver.releasePersistableUriPermission(old,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    var mode=Recording.SMART
        private set
    var quota=5_000_000_000L
        private set
    @Synchronized fun configure(recording:Recording,limit:Long) {
        require(limit>0)
        append(JSONObject().put("type","settings").put("mode",recording.name).put("quota",limit))
    }

    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("""CREATE TABLE log(id INTEGER PRIMARY KEY, pos INTEGER, len INTEGER,
            clip INTEGER, bytes INTEGER DEFAULT 0, star INTEGER DEFAULT 0, note TEXT DEFAULT '')""")
        db.execSQL("CREATE INDEX links ON log(clip,star)")
        db.execSQL("CREATE INDEX files ON log(id) WHERE clip IS NULL")
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int) = Unit
    private fun scalar(sql:String)=readableDatabase.compileStatement(sql).use { it.simpleQueryForLong() }
    fun used()=scalar("SELECT coalesce(sum(bytes),0) FROM log WHERE clip IS NULL")
    private fun input(uri:Uri)=ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(resolver.openFileDescriptor(uri,"r")))
    private fun create(type:String,title:String)=checkNotNull(Docs.createDocument(resolver,root,type,title))
    private var ready=false
    private fun children():Map<String,Pair<Uri,Long>> {
        val children=Docs.buildChildDocumentsUriUsingTree(root,Docs.getDocumentId(root))
        val columns=arrayOf(Docs.Document.COLUMN_DISPLAY_NAME,Docs.Document.COLUMN_DOCUMENT_ID,Docs.Document.COLUMN_SIZE)
        return buildMap {
            checkNotNull(resolver.query(children,columns,null,null,null)).use { c ->
                while(c.moveToNext()) put(c.getString(0),Docs.buildDocumentUriUsingTree(root,c.getString(1)) to c.getLong(2))
            }
        }
    }
    private fun index(row:JSONObject,pos:Long,len:Int) {
        if(row.getString("type")=="settings") {
            mode=Recording.valueOf(row.getString("mode"))
            quota=row.getLong("quota").also { require(it>0) }
            return
        }
        val id=row.getLong("id")
        next=maxOf(next,id+1)
        when(row.getString("type")) {
            "edit" -> writableDatabase.execSQL("UPDATE log SET star=?,note=? WHERE id=?",
                arrayOf<Any>(row.getInt("star"),row.getString("note"),id))
            "frame","iq" -> writableDatabase.execSQL("INSERT INTO log(id,pos,len,clip) VALUES(?,?,?,?)",
                arrayOf<Any?>(id,pos,len,if(row.has("clip"))row.getLong("clip") else null))
            else -> error("未知档案格式")
        }
    }
    @Synchronized fun prepare() {
        if(ready) return
        val tree=checkNotNull(location) { "请先在信号档案中授权共享目录" }
        root=Docs.buildDocumentUriUsingTree(tree,Docs.getTreeDocumentId(tree))
        if(name!="signals") root=children()[name]?.first ?: create(Docs.Document.MIME_TYPE_DIR,name)
        val entries=children()
        journal=entries["signals.jsonl"]?.first ?: create("application/octet-stream","signals.jsonl")
        val db=writableDatabase
        db.execSQL("DELETE FROM log")
        next=1
        files.clear()
        var offset=0L
        input(journal).bufferedReader().use { reader ->
            reader.forEachLine { line ->
                val len=line.toByteArray().size
                if(line.isNotEmpty()) index(JSONObject(line),offset,len)
                offset+=len+1
            }
        }
        for((title,pair) in entries) {
            val id=title.removeSuffix(".iq12").toLongOrNull() ?: continue
            if(title!="$id.iq12") continue
            next=maxOf(next,id+1)
            if(pair.second>=3) {
                files[id]=pair.first
                db.execSQL("UPDATE log SET bytes=? WHERE id=? AND clip IS NULL",arrayOf(pair.second/3*3,id))
            }
        }
        db.execSQL("DELETE FROM log WHERE clip IS NULL AND bytes=0")
        writer=ParcelFileDescriptor.AutoCloseOutputStream(checkNotNull(resolver.openFileDescriptor(journal,"rw"))).also {
            val end=it.channel.size()
            it.channel.position(end)
            if(end==offset-1) it.write(10) else check(end==offset) { "档案换行格式异常" }
        }
        ready=true
    }
    private fun append(row:JSONObject) {
        val bytes=(row.toString()+"\n").toByteArray()
        val out=checkNotNull(writer)
        val offset=out.channel.position()
        check(offset==out.channel.size()) { "档案已被外部修改，请重启后再录制" }
        out.write(bytes)
        index(row,offset,bytes.size-1)
    }
    @Synchronized fun add(time:Long,s:Setup,input:Int,json:String?,clip:Long=0,level:Int?=null):Long {
        val id=next
        val row=JSONObject().put("id",id).put("type",if(json==null)"iq" else "frame")
            .put("stamp",time).put("hz",s.hz).put("rate",s.rate).put("gain",s.gain)
            .put("rxMode",s.rxMode).put("rxDb",s.rxDb)
            .put("protocol",s.protocol).put("source",s.source).put("input",input).put("level",level)
        if(json!=null) row.put("raw",json).put("clip",clip) else row.put("file","$id.iq12")
        append(row)
        return id
    }
    fun output(id:Long):OutputStream {
        val uri=create("application/octet-stream","$id.iq12")
        files[id]=uri
        return checkNotNull(resolver.openOutputStream(uri,"w"))
    }
    fun finish(id:Long,bytes:Long) {
        if(bytes==0L) {
            files[id]?.let { check(Docs.deleteDocument(resolver,it)) }
            files.remove(id)
            writableDatabase.delete("log","id=? AND clip IS NULL",arrayOf(id.toString()))
        } else writableDatabase.execSQL("UPDATE log SET bytes=? WHERE id=?",arrayOf(bytes,id))
    }
    @Synchronized fun edit(id:Long,star:Boolean,note:String) {
        append(JSONObject().put("type","edit").put("id",id).put("star",if(star) 1 else 0).put("note",note))
    }
    // Exclude the currently open clip and all starred references.
    @Synchronized fun makeRoom(extra:Long,limit:Long=quota):Long {
        var size=used()
        if(size+extra>limit) {
            readableDatabase.rawQuery("""SELECT a.id,a.bytes FROM log a WHERE a.clip IS NULL AND a.bytes>0
                AND a.star=0 AND NOT EXISTS (SELECT 1 FROM log e WHERE e.clip=a.id AND e.star=1)
                ORDER BY a.id""",null).use { c ->
                while(size+extra>limit && c.moveToNext()) {
                    val id=c.getLong(0)
                    finish(id,0)
                    size-=c.getLong(1)
                }
            }
        }
        return limit-size
    }
    fun list(clips:Boolean,stars:Boolean,page:Int):History {
        prepare()
        val cond=(if(clips)"a.clip IS NULL" else "a.clip IS NOT NULL")+
            (if(stars)" AND a.star=1" else "")
        val rows=mutableListOf<Entry>()
        input(journal).use { stream ->
            readableDatabase.rawQuery("""SELECT a.id,a.pos,a.len,a.clip,coalesce(b.bytes,a.bytes),a.star,a.note
                FROM log a LEFT JOIN log b ON a.clip=b.id WHERE $cond ORDER BY a.id DESC LIMIT 50 OFFSET ${page*50}""",null).use { c ->
                while(c.moveToNext()){
                    val id=c.getLong(0)
                    val row=load(stream,c.getLong(1),c.getInt(2))
                    fun opt(k:String)=if(row.has(k)) row.getInt(k) else null
                    rows+=Entry(id,row.getLong("stamp"),Setup(row.getLong("hz"),row.getInt("rate"),opt("gain"),opt("protocol"),row.getString("source"),
                        if(row.has("rxMode"))row.getString("rxMode") else null,
                        if(row.has("rxDb"))row.getDouble("rxDb") else null),
                        row.getInt("input"),if(c.isNull(3))null else row.getString("raw"),if(c.isNull(3)) id else c.getLong(3),
                        c.getLong(4),c.getInt(5)!=0,c.getString(6),opt("level"))
                }
            }
        }
        return History(rows,scalar("SELECT count(*) FROM log a WHERE $cond"),used(),
            scalar("SELECT count(*) FROM log WHERE clip IS NULL"))
    }
    private fun load(stream:FileInputStream,pos:Long,len:Int):JSONObject {
        val buf=ByteBuffer.allocate(len)
        stream.channel.position(pos)
        while(buf.hasRemaining()) check(stream.channel.read(buf)>0)
        return JSONObject(buf.array().decodeToString())
    }
    fun export(out:Writer) {
        input(journal).bufferedReader().useLines { lines ->
            for(line in lines) if(line.isNotEmpty()) {
                val row=JSONObject(line)
                if(row.has("raw")) out.appendLine(row.getString("raw"))
            }
        }
    }
    @Synchronized override fun close() {
        writer?.close()
        ready=false
        super.close()
    }
    fun withSlice(entry:Entry,start:Long,count:Long,action:(PacketInput)->Unit) {
        require(start>=0 && count>0 && start<=entry.bytes/3-count)
        input(checkNotNull(files[entry.clip]) { "IQ 已清理" }).use { file ->
            check(file.channel.size()==entry.bytes) { "IQ 文件大小已改变，请重新打开档案" }
            file.channel.position(start*3)
            action(PacketInput(DataInputStream(file.buffered(192000)),true,count))
        }
    }
    fun read(id:Long,start:Long=0,count:Int?=null,consume:(ByteArray)->Boolean) {
        val uri=checkNotNull(files[id]){"IQ 文件不可用"}
        input(uri).use { file ->
            val stream=DataInputStream(file.buffered())
            val samples=file.channel.size()/3
            require(start in 0..samples && (count==null || count.toLong() in 0..samples-start)) { "IQ 片段长度已变化" }
            if(start>0) file.channel.position(start*3)
            var left=(count?.toLong() ?: (samples-start))*3
            val packed=ByteArray(32768*3)
            while(left>0) {
                val n=minOf(left,packed.size.toLong()).toInt()
                stream.readFully(packed,0,n)
                if(!consume(Iq12.unpack(packed,n))) break
                left-=n
            }
        }
    }
}
