package org.plutodroid

import android.content.Context
import android.hardware.usb.*
import java.io.*
import java.net.*

interface Transport : Closeable {
    fun send(data: ByteArray)
    fun receive(buffer: ByteArray): Int
}

fun Context.pluto(): UsbDevice? = getSystemService(UsbManager::class.java)
    .deviceList.values.firstOrNull { it.vendorId == 0x0456 && it.productId == 0xb673 }

class DirectUsb(private val conn: UsbDeviceConnection, device: UsbDevice) : Transport {
    private val iface = (0 until device.interfaceCount).map(device::getInterface)
        .firstOrNull { it.name == "IIO" && it.endpointCount >= 2 }
        ?: (0 until device.interfaceCount).map(device::getInterface).singleOrNull {
            it.id == 5 && it.endpointCount == 6 && it.interfaceClass == UsbConstants.USB_CLASS_COMM
        } ?: error("找不到 Pluto IIO 接口")
    private val input = iface.getEndpoint(0)
    private val output = iface.getEndpoint(1)
    private fun control(request: Int) {
        check(conn.controlTransfer(0x41, request, 0, iface.id, null, 0, 1500) == 0) {
            "IIO 管道操作失败 ($request)"
        }
    }
    init {
        check(input.direction == UsbConstants.USB_DIR_IN && output.direction == UsbConstants.USB_DIR_OUT)
        check(conn.claimInterface(iface, false)) { "IIO 接口被占用" }
        control(0)
        control(1)
    }
    override fun send(data: ByteArray) {
        check(conn.bulkTransfer(output, data, data.size, 2000) == data.size) { "USB 写入失败" }
    }
    override fun receive(buffer: ByteArray) = conn.bulkTransfer(input, buffer, buffer.size, 3000)
    override fun close() {
        try { control(2) } finally { conn.releaseInterface(iface); conn.close() }
    }
}

private class Bridge(private val socket: Socket, key: ByteArray) : Transport {
    private val reader = DataInputStream(socket.getInputStream())
    private val writer = DataOutputStream(socket.getOutputStream())
    init {
        socket.soTimeout = 5000
        socket.tcpNoDelay = true
        writer.write(key)
        check(reader.read() == 89) { "调试桥未连接 Pluto" }
    }
    override fun send(data: ByteArray) {
        writer.writeInt(data.size)
        writer.write(data)
    }
    override fun receive(buffer: ByteArray): Int {
        writer.writeInt(0)
        val n = reader.readInt()
        require(n in 0..buffer.size)
        reader.readFully(buffer, 0, n)
        return n
    }
    override fun close() = socket.close()
}

fun Context.bridgeKey() = File(applicationInfo.dataDir, "bridge.key")
fun Context.connect(): Transport {
    val target=endpoint()
    if(target.isNotBlank()) return NetworkIio(target.substringBeforeLast(':'),target.substringAfterLast(':').toInt())
    val device = pluto()
    if (device == null && BuildConfig.DEBUG && bridgeKey().exists()) {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress("10.0.2.2", 39433), 2000)
            return Bridge(socket, bridgeKey().readBytes())
        } catch (e: Exception) { socket.close(); throw e }
    }
    requireNotNull(device) { "请通过 USB 连接 PlutoSDR" }
    val conn = checkNotNull(getSystemService(UsbManager::class.java).openDevice(device)) { "USB 打开失败" }
    try { return DirectUsb(conn, device) } catch (e: Exception) { conn.close(); throw e }
}

// IIOD legacy text protocol uses the same command framing on USB and TCP.
class NetworkIio(host:String,port:Int):Transport {
    private val socket=Socket()
    init {
        try {
            socket.connect(InetSocketAddress(host,port),3500)
            socket.soTimeout=5000
            socket.tcpNoDelay=true
        } catch(e:Exception) { socket.close(); throw e }
    }
    private val input=socket.getInputStream()
    private val output=socket.getOutputStream()
    override fun send(data:ByteArray)=output.write(data)
    override fun receive(buffer:ByteArray)=input.read(buffer)
    override fun close()=socket.close()
}

fun Context.linkPrefs()=getSharedPreferences("pluto_link",Context.MODE_PRIVATE)
fun Context.endpoint()=linkPrefs().getString("endpoint","").orEmpty()
