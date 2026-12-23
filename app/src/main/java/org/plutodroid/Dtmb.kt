package org.plutodroid

import android.content.Context
import android.os.SystemClock.elapsedRealtime
import java.io.*
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

const val TV_RATE=10_000_000
data class DtmbMode(val pn:Int,val index:Int) {
    init { require(pn in listOf(420,595,945) && index in 3..24) }
    val qam=when(index) {
        in 3..4 -> "4qam-nr"
        in 5..10 -> "4qam"
        in 11..16 -> "16qam"
        in 17..18 -> "32qam"
        else -> "64qam"
    }
    val fec=when(index) {
        in 5..10 -> (index-5)/2+1
        in 11..16 -> (index-11)/2+1
        in 19..24 -> (index-19)/2+1
        else -> 3
    }
    val label="PN$pn · ${qam.uppercase()} · P$index"
}

// The pipeline consumes right-aligned Pluto samples. The first native stage shifts to
// CI16, then dtmb-sdr resamples, synchronizes, equalizes, deinterleaves and decodes.
private fun Context.tvCommand(mode:DtmbMode,probe:Boolean):List<String> {
    val dir=applicationInfo.nativeLibraryDir
    val pn=mode.pn
    val q=mode.qam
    return buildList {
        add("$dir/libdtmb_pipe.so")
        add("pluto12")
        fun stage(name:String,args:String) {
            add("|")
            add("$dir/libdtmb_$name.so")
            addAll(args.split(' ').filter{it.isNotEmpty()})
            add("-")
            add("-")
        }
        stage("ci8_resample","--input-rate $TV_RATE --output-rate 7560000 --input-format ci16 --output-format cf32 --workers 2 --chunk-samples 65536")
        val index=if(probe)"auto" else mode.index.toString()
        val header=if(pn==595)"direct" else "core-postfix"
        val options=if(probe)"--max-frames 32" else ""
        val body=if(pn==595 && q=="4qam")"auto" else "c3780"
        stage("c3780_extract","--input-format cf32 --auto-sync --sync-frames ${if(probe)96 else 300} "+
            "--acquisition-frames 16 --workers 2 --batch-frames 16 --pn-mode pn$pn --qam $q "+
            "--system-info-index $index --frame-body-mode $body --equalizer pn --pn-estimator wideband "+
            "--pn-wideband-block-frames 2 --pn-wideband-header-observation $header "+
            "--pn-wideband-scale-estimator masked-frame-taps --pn-mmse 0.004 --remove-dc "+
            "--normalization qam --timing-search-radius 2 --timing-search-threshold 0.45 $options")
        if(probe) return@buildList
        val interleave=if(mode.index%2==0)"mode2" else "mode1"
        stage("deinterleave_qam64","--qam $q --mode $interleave --phase 0 --workers 2 --chunk-symbols 65536")
        val rate=mode.fec
        val file="dtmb_ldpc_rate$rate.alist"
        val table=File(cacheDir,"dtmb-043-$file")
        if(!table.isFile) {
            val tmp=File.createTempFile("dtmb",".tmp",cacheDir)
            try {
                assets.open(file).use { src -> tmp.outputStream().use{src.copyTo(it)} }
                check(tmp.renameTo(table))
            } finally { tmp.delete() }
        }
        val words=when(q){"64qam"->3;"32qam"->5;"16qam"->2;else->1}
        val phase=when(q){"4qam-nr"->"--nr-frame-phase auto";"32qam"->"--qam32-frame-phase auto";else->""}
        stage("ldpc_bch_decode","--fec-rate $rate --alist ${table.absolutePath} --qam $q --codewords-per-frame $words "+
            "$phase --workers 3 --decode-batch-frames 16 --max-iterations 30 --retry-max-iterations 10 "+
            "--attenuation 0.65 --clean-frames-only --require-output --insert-discontinuity-packets")
    }
}

class TvPipeline(ctx:Context,private val mode:DtmbMode,private val probe:Boolean,
                 private val cancelled:()->Boolean,onData:(ByteArray,Int)->Unit):Closeable {
    private val proc=ProcessBuilder(ctx.tvCommand(mode,probe)).start()
    private val lines=mutableMapOf<String,String>()
    @Volatile private var error:Exception?=null
    private val log=thread(name="DTMB reports") {
        try {
            proc.errorStream.bufferedReader().useLines { source ->
                for(s in source) {
                    if('=' in s) lines[s.substringBefore('=')]=s.substringAfter('=').trim()
                    else if(s.isNotBlank()) lines["error"]=s.take(180)
                }
            }
        } catch(e:IOException) {
            // Android interrupts pending stream reads when the supervisor is stopped.
            if(!cancelled()) error=e
        }
    }
    @Volatile private var last=elapsedRealtime()
    @Volatile private var done=false
    private val watchdog=thread(name="DTMB stop") {
        try {
            while(!done) {
                if(cancelled() || elapsedRealtime()-last>12000) {
                    if(!cancelled()) error=IOException("解调超时，请检查输入和手机性能")
                    proc.destroyForcibly()
                    break
                }
                Thread.sleep(100)
            }
        } catch(_:InterruptedException) {}
    }
    private val output=thread(name="DTMB output") {
        try {
            proc.inputStream.use { src ->
                val buf=ByteArray(65536)
                while(true) {
                    val n=src.read(buf)
                    if(n<0) break
                    last=elapsedRealtime()
                    if(!probe) onData(buf,n)
                }
            }
        } catch(e:Exception) {
            if(!cancelled()) error=e
            proc.destroyForcibly()
        }
    }
    fun feed(buf:ByteArray):Boolean {
        if(cancelled()) return false
        return try {
            proc.outputStream.write(buf)
            last=elapsedRealtime()
            true
        } catch(_:IOException) {false}
    }
    override fun close() {
        try {
            runCatching { proc.outputStream.close() }
            if(!proc.waitFor(15,TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor()
                if(!cancelled()) throw IOException("等待 DTMB 解调器退出超时")
            }
            output.join()
            log.join()
            if(cancelled()) return
            error?.let{throw it}
            if(proc.exitValue()!=0 && (!probe || "acquisition_hit_count" !in lines)) {
                error("DTMB 解调器 · "+(lines["error"] ?: "退出 ${proc.exitValue()}"))
            }
        } finally {
            done=true
            watchdog.interrupt()
            proc.destroyForcibly()
        }
    }
    fun detected():DtmbMode? {
        if((lines["acquisition_hit_count"]?.toIntOrNull() ?: 0)<2 || lines["system_info_auto_locked"]!="true") return null
        val index=lines["system_info_index"]?.toIntOrNull() ?: return null
        return if(index in 3..24) DtmbMode(mode.pn,index) else null
    }
}

fun probeTv(ctx:Context,blocks:List<ByteArray>,preferred:Int,stop:()->Boolean):DtmbMode? {
    for(pn in listOf(preferred,420,945,595).distinct()) {
        if(stop()) return null
        val stage=TvPipeline(ctx,DtmbMode(pn,if(pn==595)10 else 22),true,stop){_,_->}
        stage.use { for(block in blocks) if(!it.feed(block)) break }
        stage.detected()?.let{return it}
    }
    return null
}
