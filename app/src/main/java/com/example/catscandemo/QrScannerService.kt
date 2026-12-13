package com.example.catscandemo

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.engcamera.qrprotocol.QrProtocol as Qr
import com.engcamera.qrprotocol.transferLuma
import com.engcamera.qrprotocol.trustedPeer
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executor

/** 仅在工程水印相机主动绑定期间存在。复用猫头枪已有的 ML Kit，不占摄像头，不读写历史或调用局域网同步。 */
class QrScannerService : Service() {
    private val thread = HandlerThread("engCamera-QR")
    private lateinit var worker: Handler
    private lateinit var endpoint: Messenger
    private var scanner: BarcodeScanner? = null
    private var busy = false
    private var nv21 = ByteArray(0)

    override fun onCreate() {
        super.onCreate()
        thread.start()
        worker = Handler(thread.looper) { message ->
            try {
                receive(message)
            } catch (_: Exception) {
                reply(message.replyTo, Qr.ERROR, message.arg1)
            } catch (_: LinkageError) {
                // 原生库加载失败时由主程序显示插件不可用，拍照仍可继续。
                reply(message.replyTo, Qr.ERROR, message.arg1)
            }
            true
        }
        endpoint = Messenger(worker)
    }

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    @Suppress("DEPRECATION")
    private fun receive(message: Message) {
        val target = message.replyTo
        val id = message.arg1
        val pipe = message.data.getParcelable<ParcelFileDescriptor>(Qr.PIPE)
        val image = pipe.use {
            if (target == null || !trustedPeer(Qr.HOST_PACKAGE, message.sendingUid)) return
            if (message.what == Qr.HELLO && id == Qr.VERSION) {
                if (scanner == null) {
                    scanner = BarcodeScanning.getClient(
                        BarcodeScannerOptions.Builder()
                            .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
                            .build(),
                    )
                }
                reply(target, Qr.READY, Qr.VERSION)
                return
            }
            val w = message.data.getInt(Qr.WIDTH)
            val h = message.data.getInt(Qr.HEIGHT)
            val rotation = message.data.getInt(Qr.ROTATION, -1)
            if (message.what != Qr.FRAME || busy || pipe == null ||
                scanner == null || !Qr.accepts(w, h, rotation)
            ) {
                reply(target, Qr.ERROR, id)
                return
            }
            // 只有 Y 平面跨进程传输。补中性 VU 让 ML Kit 使用标准 NV21 输入。
            val count = w * h
            if (nv21.size != count * 3 / 2) {
                nv21 = ByteArray(count * 3 / 2).also { it.fill(0x80.toByte(), count) }
            }
            pipe.transferLuma(nv21, count, write = false)
            InputImage.fromByteArray(nv21, w, h, rotation, InputImage.IMAGE_FORMAT_NV21)
        }
        // Message 由系统回收。回调只捕获当前帧 ID 和客户端的回复端点。
        val task = checkNotNull(scanner).process(image)
        busy = true
        task.addOnCompleteListener(Executor { worker.post(it) }) { result ->
            busy = false
            if (result.isSuccessful) {
                val text = result.result.firstNotNullOfOrNull { it.rawValue }
                reply(target, Qr.RESULT, id, text?.takeIf { it.length <= Qr.MAX_TEXT })
            } else {
                reply(target, Qr.ERROR, id)
            }
        }
    }

    private fun reply(target: Messenger?, type: Int, id: Int, text: String? = null) {
        if (target == null) return
        val message = Message.obtain().apply {
            what = type
            arg1 = id
            if (text != null) data.putString(Qr.TEXT, text)
        }
        try {
            target.send(message)
        } catch (_: RemoteException) {
            // 相机已经关闭。
        }
    }

    override fun onDestroy() {
        worker.post {
            scanner?.close()
            scanner = null
            nv21 = ByteArray(0)
        }
        thread.quitSafely()
        super.onDestroy()
    }
}
