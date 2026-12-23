package org.plutodroid

import kotlin.math.*

private fun db(power:Double) = (10*log10(max(1e-10,power/(2048.0*2048)))).toFloat()

// Preserve bipolar extrema even when one display column covers thousands of cycles.
class Trace(n:Int) {
    val low=FloatArray(n){Float.POSITIVE_INFINITY}
    val high=FloatArray(n){Float.NEGATIVE_INFINITY}
    fun add(x:Int,value:Float) {
        low[x]=min(low[x],value)
        high[x]=max(high[x],value)
    }
}

class Lab(val count:Int,val rate:Int) {
    init { require(count>0 && rate>0) }
    val width=min(960,count)
    val i=Trace(width)
    val q=Trace(width)
    val envelope=Trace(width)
    val spectrum=Spectrum(count)
    // Aggregate phase vectors before taking their angle for the overview.
    private val columnDot=DoubleArray(width)
    private val columnCross=DoubleArray(width)
    val phaseTrace=Trace(width)
    val step=maxOf(1,rate/250000,(count-1)/1000000+1)
    val levels=FloatArray((count-1)/step+1)
    val frequency=FloatArray(levels.size)
    private var pos=0
    private var prevI=0
    private var prevQ=0
    private var power=0.0
    private var dot=0.0
    private var cross=0.0
    private var peak=0
    val peakDb get()=db(peak.toDouble())

    private fun sample(data:ByteArray,p:Int)=
        (((data[p].toInt() and 255) or (data[p+1].toInt() shl 8)) shl 20) shr 20

    fun feed(data:ByteArray) {
        require(data.size%4==0 && data.size/4<=count-pos)
        for(p in data.indices step 4) {
            val a=sample(data,p)
            val b=sample(data,p+2)
            val x=(pos.toLong()*width/count).toInt()
            i.add(x,a.toFloat())
            q.add(x,b.toFloat())
            val v=a*a+b*b
            peak=max(peak,v)
            envelope.add(x,sqrt(v.toFloat()))
            spectrum.accept(pos,a,b)
            power+=v
            val real=a*prevI+b*prevQ
            val imag=b*prevI-a*prevQ
            dot+=real
            cross+=imag
            columnDot[x]+=real
            columnCross[x]+=imag
            prevI=a
            prevQ=b
            val j=pos/step
            pos++
            if(pos%step==0 || pos==count) {
                levels[j]=db(power/(pos-j*step))
                frequency[j]=(atan2(cross,dot)*rate/(2*PI)).toFloat()
                power=0.0
                dot=0.0
                cross=0.0
            }
        }
    }

    fun finish():Lab {
        check(pos==count){"IQ 文件不完整"}
        for(x in 0 until width) {
            phaseTrace.add(x,(atan2(columnCross[x],columnDot[x])*rate/(2*PI)).toFloat())
        }
        return this
    }
}

// Uniformly sample up to eight FFT frames per time row, retaining the strongest bin values.
class Spectrum(count:Int) {
    val bins=512
    private val frames=min(1536,max(1,count/bins))
    val rows=min(192,frames)
    val pixels=FloatArray(rows*bins){-100f}
    val peaks=FloatArray(bins){-100f}
    private val fft=ComplexFft(bins)
    private val re=DoubleArray(bins)
    private val im=DoubleArray(bins)
    private val length=min(count,bins)
    private val window=DoubleArray(length){0.5-0.5*cos(2*PI*(it+0.5)/length)}
    private val scale=window.sum().pow(2)
    private val reverse=IntArray(bins){Integer.reverse(it) ushr 23}
    private val span=count-length
    private var start=span/2
    private var frame=0
    init { if(frames>1) start=0 }

    fun accept(pos:Int,i:Int,q:Int) {
        if(pos<start || frame>=frames) return
        val k=pos-start
        val j=reverse[k]
        re[j]=i*window[k]
        im[j]=q*window[k]
        if(k+1!=length) return
        fft.transform(re,im)
        val row=frame*rows/frames
        for(b in peaks.indices) {
            val n=(b+bins/2)%bins
            val value=db((re[n]*re[n]+im[n]*im[n])/scale)
            val index=row*bins+b
            pixels[index]=max(pixels[index],value)
            peaks[b]=max(peaks[b],value)
        }
        frame++
        if(frame<frames) start=(span.toLong()*frame/(frames-1)).toInt()
    }
}

data class Pulse(val start:Int,val high:Int,val low:Int)
// Half-open sample positions relative to the selected IQ window.
data class LabFrame(val code:String,val start:Int,val end:Int)
data class Bits(val encoding:String,val frames:List<LabFrame>,val split:Double) {
    val rows=frames.map{it.code}
    val groups=frames.groupBy{it.code}.values.sortedByDescending{it.size}
    val common=rows.groupingBy{it}.eachCount().maxBy{it.value}
    fun hex(bits:String)=bits.chunked(4).joinToString("") {
        if(it.length==4 && '?' !in it) it.toInt(2).toString(16).uppercase() else " [$it]"
    }
}

class Pulses(val lab:Lab,manual:Float?=null):Timings(1e6*lab.step/lab.rate,lab.step,lab.count) {
    val gate:Float
    val separation:Float
    val tones:Pair<Int,Int>?
    val candidates:List<Bits>
    var truncated=false
        private set

    init {
        // Two means on smoothed power. Histogram avoids sorting the entire recording.
        val hist=IntArray(105)
        val levels=lab.levels
        for(j in levels.indices) hist[smooth(j).roundToInt()+100]++
        var a=hist.indexOfFirst{it>0}.toFloat()-100
        var b=hist.indexOfLast{it>0}.toFloat()-100
        repeat(12) {
            var l=0L
            var h=0L
            var nl=0
            var nh=0
            for(k in hist.indices) {
                val v=k-100
                if(v<(a+b)/2) { l+=v.toLong()*hist[k]; nl+=hist[k] }
                else { h+=v.toLong()*hist[k]; nh+=hist[k] }
            }
            if(nl>0) a=l.toFloat()/nl
            if(nh>0) b=h.toFloat()/nh
        }
        separation=b-a
        gate=manual ?: if(separation<8) b+6 else (a+b)/2
        tones=findTones(if(manual==null && separation<8) a-6 else gate)
        var on=false
        var start=0
        var end=0
        fun emit(next:Int) {
            if(end-start>=2) edges.add(Pulse(start,end-start,next-end))
        }
        for(j in levels.indices) {
            val v=smooth(j)
            if(!on && v>=gate+1) {
                emit(j)
                if(edges.size>=20000) { truncated=true; break }
                start=j
                on=true
            } else if(on && v<gate-1) {
                end=j
                on=false
            }
        }
        if(!truncated) {
            if(on) end=levels.size
            emit(levels.size)
        }
        candidates=if(edges.size>=6 && (manual!=null || separation>=8))
            listOfNotNull(decode(true),decode(false)) else emptyList()
    }

    private fun smooth(j:Int):Float {
        val v=lab.levels
        return (v[max(0,j-1)]+v[j]+v[min(j+1,v.lastIndex)])/3
    }

    // Look for two narrow, well-populated modes of differential phase.
    private fun findTones(floor:Float):Pair<Int,Int>? {
        val hist=IntArray(512)
        var n=0
        for(j in lab.frequency.indices) if(lab.levels[j]>max(floor,-90f)) {
            val k=(lab.frequency[j]*512/lab.rate+256).roundToInt().coerceIn(0,511)
            hist[k]++
            n++
        }
        if(n<32) return null
        val top=hist.indices.maxBy{hist[it]}
        val other=hist.indices.filter{abs(it-top)>5}.maxBy{hist[it]}
        if(hist[other]<n*0.08 || hist[top]+hist[other]<n*0.5) return null
        fun hz(k:Int)=((k-256)*lab.rate.toLong()/512).toInt()
        return hz(min(top,other)) to hz(max(top,other))
    }

}

open class Timings(val unit:Double,private val step:Int,private val count:Int) {
    val edges=ArrayList<Pulse>()
    val high by lazy { histogram(true) }
    val low by lazy { histogram(false) }
    // Merge timing jitter within 12% (at least one analysis step).
    private fun histogram(mark:Boolean):List<Pair<Int,Int>> {
        val groups=mutableListOf<Pair<Int,Int>>()
        var sum=0L
        var size=0
        for(v in edges.map{if(mark) it.high else it.low}.filter{it>0}.sorted()) {
            if(size>0 && v>sum.toDouble()/size*1.12+1) {
                groups.add((sum.toDouble()/size).roundToInt() to size)
                sum=0
                size=0
            }
            sum+=v
            size++
        }
        if(size>0) groups.add((sum.toDouble()/size).roundToInt() to size)
        return groups.sortedByDescending{it.second}.take(6)
    }

    fun decode(mark:Boolean):Bits? {
        if(edges.size<6) return null
        val modes=(if(mark) high else low).take(2).map{it.first}.sorted()
        if(modes.size<2) return null
        val (short,long)=modes
        if(long<short*1.45 || long>short*5) return null
        val gap=max(long*1.4,(low.firstOrNull()?.first ?: 0)*1.35)
        // Isolated chance matches in a long unrelated capture are poor evidence.
        val matching=edges.count {
            val v=if(mark) it.high else it.low
            abs(v-short)<=max(1.0,short*0.22) || abs(v-long)<=max(1.0,long*0.22)
        }
        if(matching<edges.size*0.55) return null
        val frames=mutableListOf<LabFrame>()
        var begin=edges.first().start
        val bits=StringBuilder()
        fun flush(last:Pulse) {
            if(bits.length in 6..512 && bits.count{it=='?'}<=bits.length/8 &&
                '1' in bits && '0' in bits) {
                val end=min(count.toLong(),(last.start+last.high).toLong()*step).toInt()
                frames.add(LabFrame(bits.toString(),begin*step,end))
            }
            bits.clear()
        }
        for((idx,p) in edges.withIndex()) {
            val boundary=p.low>=gap || idx==edges.lastIndex
            if(mark || !boundary) {
                val v=if(mark) p.high else p.low
                bits.append(when {
                    abs(v-short)<=max(1.0,short*0.22) -> '0'
                    abs(v-long)<=max(1.0,long*0.22) -> '1'
                    else -> '?'
                })
            }
            if(boundary) {
                flush(p)
                if(idx<edges.lastIndex) begin=edges[idx+1].start
            }
        }
        return if(frames.isEmpty()) null else Bits(if(mark)"PWM" else "PPM",frames,(short+long)*unit/2)
    }
}

// Retain a compact reference, never the IQ buffer or the phase/level arrays.
class LabSnapshot(val clip:Long,val start:Long,val center:Long,p:Pulses) {
    private val labRate=p.lab.rate
    val startMs=start*1000.0/labRate
    val durationMs=p.lab.count*1000.0/labRate
    val peak=p.lab.peakDb
    val gate=p.gate
    val pulseCount=p.edges.size
    val truncated=p.truncated
    val widths=p.high.take(3).map{(it.first*p.unit).roundToInt()}
    val envelope=p.lab.envelope.high.copyOf()
    val candidates=p.candidates
    val peakHz:Long?=p.lab.spectrum.run {
        val bin=peaks.indices.maxBy{peaks[it]}
        if(peaks[bin]<=-100f) null else center+((bin-bins/2)*labRate.toDouble()/bins).roundToLong()
    }
}

class FrameDiff(val a:String,val b:String) {
    val overlap=min(a.length,b.length)
    val unknown=(0 until overlap).count{a[it]=='?' || b[it]=='?'}
    val changed=(0 until overlap).filter{a[it]!='?' && b[it]!='?' && a[it]!=b[it]}
    val extra=abs(a.length-b.length)
}
