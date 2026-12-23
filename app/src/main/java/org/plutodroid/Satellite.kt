package org.plutodroid

import kotlin.math.*
import java.io.*
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Spherical Earth and a geostationary orbit. Longitude is positive east.
fun pointing(lat:Double,lon:Double,orbit:Double):Pair<Double,Double> {
    require(lat in -90.0..90.0 && lon in -180.0..180.0 && orbit in -180.0..180.0)
    val phi=Math.toRadians(lat)
    val delta=Math.toRadians(orbit-lon)
    val east=sin(delta)
    val north=-sin(phi)*cos(delta)
    val up=cos(phi)*cos(delta)-6378.137/42164.0
    val az=(Math.toDegrees(atan2(east,north))+360)%360
    return az to Math.toDegrees(atan2(up,hypot(east,north)))
}

data class DvbConfig(val symbol:Int,val s2:Boolean,val fec:String,val invert:Boolean) {
    fun command(rate:Int):List<String> {
        require(symbol in 10000..rate/2){"符号率应在 10 k 到 ${rate/2000} kSym/s 之间"}
        return listOf("--s16","-f",rate.toString(),"--sr",symbol.toString(),"--standard",
            if(s2)"DVB-S2" else "DVB-S","--anf","0","--fastlock","--sampler","linear")+
            if(s2) listOf("--ldpc-bf","20") else listOf("--cr",fec)
    }
}

class DvbStream(binary:String,config:DvbConfig,rate:Int,dest:OutputStream):Closeable {
    private val child=ProcessBuilder(listOf(binary)+config.command(rate)).start()
    private val invert=config.invert
    private val errors=StringBuilder()
    @Volatile var packets=0L
        private set
    @Volatile private var failure:Exception?=null
    private val log=thread {
        child.errorStream.bufferedReader().forEachLine{ if(errors.length<512) errors.appendLine(it) }
    }
    private val drain=thread {
        try {
            val packet=ByteArray(188)
            DataInputStream(child.inputStream.buffered()).use { src ->
                while(true) {
                    val sync=src.read()
                    if(sync<0) break
                    check(sync==0x47){"TS 同步字节错误"}
                    packet[0]=0x47
                    src.readFully(packet,1,187)
                    dest.write(packet)
                    packets++
                }
            }
        } catch(e:Exception) {failure=e;child.destroyForcibly()}
    }
    fun feed(data:ByteArray) {
        failure?.let{throw it}
        // Sign extend both right-aligned 12-bit components to signed CS16.
        for(j in data.indices step 2) {
            val v=((data[j].toInt() and 255) or (data[j+1].toInt() shl 8)) shl 20 shr 20
            val x=if(invert && j%4==2) -v else v
            data[j]=x.toByte()
            data[j+1]=(x shr 8).toByte()
        }
        child.outputStream.write(data)
    }
    override fun close() {
        try {
            child.outputStream.close()
            check(child.waitFor(15,TimeUnit.SECONDS)){"解调器退出超时"}
            drain.join()
            log.join()
            failure?.let{throw it}
            check(child.exitValue()==0){"解调器退出 ${child.exitValue()} · $errors"}
        } finally {
            child.destroyForcibly()
            drain.join()
            log.join()
        }
    }
}
