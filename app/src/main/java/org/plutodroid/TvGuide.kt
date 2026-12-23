package org.plutodroid

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

data class TvProgram(val id:Int,val name:String,val codec:String,val pay:Boolean)

// PAT -> PMT establishes a television service. SDT provides the broadcaster's label.
// Ignore bad CRCs and reset incomplete sections across packet loss or discontinuities.
class TvGuide {
    private val streams=mutableMapOf<Int,Int>()
    private val videos=mutableMapOf<Int,String>()
    private val labels=mutableMapOf<Int,String>()
    private val encrypted=mutableSetOf<Int>()
    private val sections=mutableMapOf<Int,Section>()
    val programs get()=videos.map { (id,codec) ->
        TvProgram(id,labels[id]?.takeIf{it.isNotBlank()} ?: "节目 $id",codec,id in encrypted)
    }.sortedBy{it.id}
    val named get()=videos.isNotEmpty() && videos.keys.all{it in labels}
    private fun ByteArray.u(i:Int)=this[i].toInt() and 255
    private fun ByteArray.word(i:Int)=u(i)*256+u(i+1)
    private fun ByteArray.len(i:Int)=word(i) and 4095

    fun feed(ts:ByteArray,offset:Int=0) {
        if(offset<0 || offset+188>ts.size || ts.u(offset)!=0x47) return
        val pid=ts.word(offset+1) and 8191
        if(pid!=0 && pid!=17 && pid !in streams) return
        val flags=ts.u(offset+3)
        if(flags and 16==0) return
        val state=sections.getOrPut(pid){Section()}
        if(ts.u(offset+1) and 128!=0 || flags and 192!=0) {state.data.reset();return}
        val end=offset+188
        var i=offset+4
        if(flags and 32!=0) i+=ts.u(i)+1
        if(i>=end) return
        val counter=flags and 15
        if((state.counter+1)%16!=counter) state.data.reset()
        state.counter=counter
        if(ts.u(offset+1) and 64!=0) {
            val start=i+1+ts.u(i)
            if(start>end) return
            if(state.data.size()>0) state.add(pid,ts,i+1,start)
            state.data.reset()
            i=start
        } else if(state.data.size()==0) return
        state.add(pid,ts,i,end)
    }

    private inner class Section {
        val data=ByteArrayOutputStream()
        var counter=-1
        var size=0
        fun add(pid:Int,b:ByteArray,from:Int,end:Int) {
            for(i in from until end) {
                if(data.size()==0 && b.u(i)==255) break
                data.write(b.u(i))
                if(data.size()==3) size=3+data.toByteArray().len(1)
                if(data.size()>=3 && data.size()==size) {
                    parse(pid,data.toByteArray())
                    data.reset()
                }
            }
        }
    }

    private fun parse(pid:Int,b:ByteArray) {
        val end=b.size-4
        if(end<8 || b.u(5) and 1==0) return
        var crc=-1
        for(v in b) {
            crc=crc xor (v.toInt() shl 24)
            repeat(8){crc=if(crc<0) (crc shl 1) xor 0x04c11db7 else crc shl 1}
        }
        if(crc!=0) return
        when(b.u(0)) {
            0 -> if(pid==0) {
                for(i in 8..end-4 step 4) {
                    val id=b.word(i)
                    if(id!=0) streams[b.word(i+2) and 8191]=id
                }
            }
            2 -> {
                val id=streams[pid] ?: return
                if(id!=b.word(3) || end<12) return
                var i=12+b.len(10)
                if(i>end) return
                descriptors(b,12,i,id)
                while(i+5<=end) {
                    val next=i+5+b.len(i+3)
                    if(next>end) return
                    descriptors(b,i+5,next,id)
                    val codec=when(b.u(i)) {
                        1,2 -> "MPEG-2"
                        0x10 -> "MPEG-4"
                        0x1b -> "H.264"
                        0x24 -> "HEVC"
                        0x42 -> "AVS/AVS+"
                        0xd2 -> "AVS2"
                        0xd4 -> "AVS3"
                        else -> null
                    }
                    if(codec!=null) videos[id]=codec
                    i=next
                }
            }
            0x42 -> if(pid==17) {
                var i=11
                while(i+5<=end) {
                    val id=b.word(i)
                    val next=i+5+b.len(i+3)
                    if(next>end) return
                    if(b.u(i+3) and 16!=0) encrypted.add(id)
                    descriptors(b,i+5,next,id)
                    i=next
                }
            }
        }
    }

    private fun descriptors(b:ByteArray,from:Int,end:Int,id:Int) {
        var i=from
        while(i+2<=end) {
            val next=i+2+b.u(i+1)
            if(next>end) return
            when(b.u(i)) {
                9 -> encrypted.add(id)
                0x48 -> if(i+5<=next) {
                    val p=i+4+b.u(i+3)
                    if(p<next && p+1+b.u(p)<=next) {
                        val bytes=b.copyOfRange(p+1,p+1+b.u(p))
                        labels[id]=label(bytes)
                    }
                }
            }
            i=next
        }
    }

    private fun label(b:ByteArray):String {
        if(b.isEmpty()) return ""
        val charset=when(b.u(0)) {
            0x11 -> "UTF-16BE"
            0x13 -> "GB18030"
            0x14 -> "Big5"
            0x15 -> "UTF-8"
            else -> null
        }
        val s=if(charset!=null) String(b,1,b.size-1,Charset.forName(charset))
        else runCatching{b.decodeToString(throwOnInvalidSequence=true)}.getOrElse{String(b,Charset.forName("GB18030"))}
        return s.filterNot{it.isISOControl()}.trim()
    }
}
