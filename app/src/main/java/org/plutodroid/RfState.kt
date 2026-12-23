package org.plutodroid

import android.content.Context
import androidx.compose.runtime.*

class RfState(context:Context,name:String="rf_controls") {
    private val prefs=context.getSharedPreferences(name,Context.MODE_PRIVATE)
    private val profiles=mutableStateMapOf<RfTool,RfProfile>()
    var caps by mutableStateOf(RfCaps())
    var rx by mutableStateOf<Readback?>(null)
    var tx by mutableStateOf<Double?>(null)
    var meter by mutableStateOf(RfMeter())
    var current by mutableStateOf<RfTool?>(null)
    var transmitting by mutableStateOf(false)
    init {
        for(tool in RfTool.entries) {
            val d=tool.defaults()
            profiles[tool]=RfProfile(prefs.getString("$tool.mode",d.mode)!!,
                prefs.getString("$tool.rx",null)?.toDoubleOrNull() ?: d.rx,
                prefs.getString("$tool.tx",null)?.toDoubleOrNull() ?: d.tx)
        }
    }
    operator fun get(tool:RfTool)=profiles.getValue(tool)
    fun save(tool:RfTool,p:RfProfile) {
        prefs.edit().putString("$tool.mode",p.mode).putString("$tool.rx",dbText(p.rx))
            .putString("$tool.tx",dbText(p.tx)).apply()
        profiles[tool]=p
    }
    fun begin() {
        current=null
        rx=null
        tx=null
        meter=RfMeter()
        transmitting=false
    }
}

fun rfTool(page:Int,talk:Boolean=false)=when(page) {
    1 -> RfTool.RTL
    2,11 -> RfTool.TEST
    10 -> RfTool.MONITOR
    12 -> RfTool.SAT
    14 -> RfTool.TV
    4 -> RfTool.SWEEP
    5 -> if(talk) RfTool.TALK else RfTool.RADIO
    7 -> RfTool.RAW
    8 -> RfTool.DATA
    else -> null
}
