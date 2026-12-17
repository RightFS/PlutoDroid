package org.plutodroid

import android.app.*
import android.content.Intent
import android.os.PowerManager

// Keep USB capture running when the user locks the screen. Never restart a recording automatically.
class RawService: Service() {
    companion object {
        @Volatile var active:Radio?=null
    }
    private var wake:PowerManager.WakeLock?=null
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val radio=active
        if(intent?.action=="stop") {
            radio?.stop=true
            if(radio==null) stopSelf()
            return START_NOT_STICKY
        }
        try {
            val channel="raw"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel,"RAW 录制",NotificationManager.IMPORTANCE_LOW))
            val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
            val stop=PendingIntent.getService(this,1,Intent(this,RawService::class.java)
                .setAction("stop"),PendingIntent.FLAG_IMMUTABLE)
            val note=Notification.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("PlutoDroid · RAW 录制").setContentText("${radio?.rawFrequency} MHz · 原始 IQ")
                .setContentIntent(open).setOngoing(true)
                .addAction(Notification.Action.Builder(null,"停止录制",stop).build()).build()
            startForeground(73,note)
            if(radio==null) stopSelf()
            else if(wake==null) wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"PlutoDroid:Raw").apply { acquire() }
        } catch(e:Exception) {
            radio?.rawFailure="无法启动后台录制 · ${e.message}"
            radio?.stop=true
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        wake?.let { if(it.isHeld) it.release() }
        super.onDestroy()
    }
}
