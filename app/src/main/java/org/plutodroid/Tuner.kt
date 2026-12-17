package org.plutodroid

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.os.SystemClock.elapsedRealtime
import androidx.compose.runtime.*
import java.util.Locale

// Keep the order synchronized with modem.h.
enum class Demod(val label: String, val step: Int) {
    WFM("广播 FM",100000), STEREO("FM 立体声",100000), NFM("窄带 FM",12500),
    FM("语音 FM",25000), AM("AM",5000), AM_WIDE("宽带 AM",9000),
    USB("上边带",1000), LSB("下边带",1000), CW("CW",100), DSB("双边带",1000)
}

data class Station(val hz: Long, val mode: Demod, val shift: Long=0, val us: Int=50) {
    val rf get()=hz+shift
    val canTalk get()=mode==Demod.NFM && shift==0L && voiceChannel(hz)
    fun key() = "$hz,${mode.name},$shift,$us"
    companion object {
        fun parse(s: String): Station? = runCatching {
            val parts=s.split(',')
            Station(parts[0].toLong(),Demod.valueOf(parts[1]),parts[2].toLong(),parts[3].toInt())
        }.getOrNull()
    }
}

data class DialBand(val name:String,val mhz:String,val mode:Demod,val step:Int=mode.step)
val dialBands=listOf(
    DialBand("调频广播","98.1",Demod.STEREO), DialBand("航空 AM","125.0",Demod.AM,25000),
    DialBand("中波","1.008",Demod.AM,9000), DialBand("短波 49 m","6.1",Demod.AM),
    DialBand("短波 31 m","9.65",Demod.AM), DialBand("短波 25 m","11.8",Demod.AM),
    DialBand("短波 19 m","15.2",Demod.AM), DialBand("短波 16 m","17.7",Demod.AM),
    DialBand("长波","0.225",Demod.AM,9000), DialBand("40 m","7.1",Demod.LSB),
    DialBand("20 m","14.2",Demod.USB), DialBand("10 m","28.4",Demod.USB),
    DialBand("6 m","50.15",Demod.USB), DialBand("2 m","145.5",Demod.NFM),
    DialBand("70 cm","433.5",Demod.NFM), DialBand("海事 VHF","156.8",Demod.FM),
    DialBand("气象 VHF","162.55",Demod.FM), DialBand("卫星 VHF","137.5",Demod.FM),
    DialBand("23 cm","1296.2",Demod.USB), DialBand("13 cm","2400.1",Demod.USB)
)
fun dialText(hz: Long)=String.format(Locale.US,"%.6f",hz/1e6).trimEnd('0').trimEnd('.')
fun dialHz(text: String)=text.trim().toBigDecimal().movePointRight(6).longValueExact()

object Modem {
    init {System.loadLibrary("plutoaudio")}
    external fun create(mode:Int,offset:Int,us:Int):Long
    external fun receive(h:Long,iq:ByteArray,pcm:ShortArray,volume:Float,gate:Float,stats:FloatArray):Int
    external fun release(h:Long)
    external fun measureRails(raw:ByteArray):Long
    external fun score(iq:ByteArray):Float
    external fun voice():Long
    external fun modulate(h:Long,pcm:ShortArray,iq:ByteArray):Int
    external fun endVoice(h:Long)
}

class Tuner(context:Context) {
    private val prefs=context.getSharedPreferences("stations",Context.MODE_PRIVATE)
    var station by mutableStateOf(Station(98100000,Demod.STEREO))
        private set
    var step by mutableIntStateOf(100000)
    var favorites by mutableStateOf(prefs.getStringSet("saved",emptySet()).orEmpty().mapNotNull(Station::parse).sortedBy { it.hz })
    var candidates by mutableStateOf(emptyList<Long>())
    var volume by mutableFloatStateOf(.4f)
    var gate by mutableFloatStateOf(-100f)
    var db by mutableFloatStateOf(-100f)
    var stereo by mutableStateOf(false)
    var armed by mutableStateOf(false)
        private set
    var pressed by mutableStateOf(false)
        private set
    var transmitting by mutableStateOf(false)
        private set
    @Volatile private var deadline=0L
    @Volatile private var active: Station?=null
    var rxReady by mutableStateOf(false)
        private set
    var converter by mutableStateOf(prefs.getLong("converter",125000000L))
    fun rememberShift(hz:Long) {
        converter=hz
        prefs.edit().putLong("converter",hz).apply()
    }
    fun select(s: Station, increment: Int=step) {
        if (s.hz !in 1..6000000000L || s.rf !in 1..6000000000L || transmitting || pressed) return
        disarm()
        station=s
        step=increment
    }
    fun save() {
        favorites=if(station in favorites) favorites-station else (favorites+station).sortedBy { it.hz }
        prefs.edit().putStringSet("saved",favorites.map {it.key()}.toSet()).apply()
    }
    fun arm(s:Station) {
        if (s==station && s==active && s.canTalk && rxReady) armed=true
    }
    fun press() {
        if (!armed || active!=station || !station.canTalk || !rxReady || transmitting) return
        deadline=elapsedRealtime()+30000
        pressed=true
    }
    fun release() {
        deadline=0
        pressed=false
    }
    fun disarm() {release();armed=false}
    private fun held(s:Station) = deadline>elapsedRealtime() && armed && pressed && station==s && s.canTalk

    fun run(iio:Iio, stopped:()->Boolean, report:(String)->Unit) {
        val limits=iio.rxLimits()
        try {
            while(!stopped()){
                val s=station
                require(s.rf in limits) {
                    "设备范围 ${dialText(limits.first)}–${dialText(limits.last)} MHz，请检查上变频设置"
                }
                active=s
                report("正在调谐…")
                play(iio,s,limits,stopped,report)
                if (held(s) && !stopped()) {
                    try {
                        report("正在切换到发射")
                        voice(iio,s,{held(s) && !stopped()},report)
                    } finally {
                        if (deadline!=0L && elapsedRealtime()>=deadline) disarm()
                        release()
                        transmitting=false
                    }
                }
            }
        } finally {
            active=null
            rxReady=false
            disarm()
            stereo=false
            db=-100f
        }
    }

    private fun play(iio:Iio,s:Station,limits:LongRange,stopped:()->Boolean,report:(String)->Unit) {
        // Park the direct-conversion LO outside the narrow voice channel.
        val offset = if (s.mode==Demod.WFM || s.mode==Demod.STEREO) 0
            else if(s.rf-62500 in limits) 62500 else -62500
        val fmt=AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val track=AudioTrack.Builder().setAudioFormat(fmt)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setBufferSizeInBytes(maxOf(48000,AudioTrack.getMinBufferSize(48000,fmt.channelMask,fmt.encoding))).build()
        val dsp=Modem.create(s.mode.ordinal,offset,s.us)
        val pcm=ShortArray(8192)
        val stats=FloatArray(2)
        var adapter:Decimator?=null
        var last=0L
        try {
            var queued=0
            iio.tool=rfTool(5,s.canTalk)
            iio.stream(s.rf-offset,decodeRate=500000) {data,rate ->
                if (stopped() || s!=station || held(s)) return@stream false
                val iq=if(rate==500000)data else {
                    if(adapter==null) adapter=Decimator(rate,500000)
                    adapter!!.convert(data,plutoFormat=true)
                }
                val n=Modem.receive(dsp,iq,pcm,volume,gate,stats)
                check(n>0) { "音频解调失败" }
                var pos=0
                while(pos<n && !stopped() && !held(s)) {
                    if (track.playState!=AudioTrack.PLAYSTATE_PLAYING && queued+n-pos>track.bufferSizeInFrames*2)
                        track.play()
                    val written=track.write(pcm,pos,n-pos,AudioTrack.WRITE_BLOCKING)
                    check(written>0) { "音频设备已断开" }
                    pos+=written
                    queued+=written
                    if(track.playState!=AudioTrack.PLAYSTATE_PLAYING && queued>=12000) track.play()
                }
                val now=elapsedRealtime()
                if (now-last>120) {
                    last=now
                    rxReady=true
                    db=stats[0]
                    stereo=stats[1]>0
                    report("接收 · ${s.mode.label} · ${dialText(s.hz)} MHz")
                }
                !stopped() && s==station && !held(s)
            }
        } finally {
            rxReady=false
            stereo=false
            Modem.release(dsp)
            track.release()
        }
    }

    @SuppressLint("MissingPermission")
    private fun voice(iio:Iio,s:Station,holding:()->Boolean,report:(String)->Unit) {
        val phy=iio.nodes.first { it.name=="ad9361-phy" }
        val dac=iio.nodes.first { it.name=="cf-ad9361-dds-core-lpc" }
        val mic=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,maxOf(8192,AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)))
        val voice=Modem.voice()
        val block=ShortArray(512)
        val iq=ByteArray(64000)
        try {
            check(mic.state==AudioRecord.STATE_INITIALIZED) { "麦克风不可用" }
            val db=iio.rf[RfTool.TALK].tx
            iio.talk(phy,dac,s.hz,db,holding,{
                iio.rf.tx=db
                iio.rf.transmitting=true
                transmitting=true
                report("发射 · NFM · ${dialText(s.hz)} MHz")
            }){
                if(mic.recordingState!=AudioRecord.RECORDSTATE_RECORDING){
                    mic.startRecording()
                }
                check(mic.read(block,0,block.size)==block.size) { "麦克风中断" }
                check(Modem.modulate(voice,block,iq)==iq.size)
                iq
            }
        } finally {
            iio.rf.transmitting=false
            mic.release()
            Modem.endVoice(voice)
        }
    }
}
