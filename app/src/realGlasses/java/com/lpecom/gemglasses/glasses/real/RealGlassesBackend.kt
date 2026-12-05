package com.lpecom.gemglasses.glasses.real

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import com.lpecom.gemglasses.glasses.CameraPermission
import com.lpecom.gemglasses.glasses.GlassesBackend
import com.lpecom.gemglasses.glasses.GlassesDevice
import com.lpecom.gemglasses.glasses.RegistrationState
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Real integration with the Meta Wearables Device Access Toolkit (1.1.0).
 *
 * Compiled only when `mwdat` is on the classpath (`gemglasses.useRealGlasses=true`).
 */
@Suppress("unused")
class RealGlassesBackend(private val context: Context) : GlassesBackend {

    override val registrationState: Flow<RegistrationState> =
        Wearables.registrationState.map { status ->
            status.toDomainRegistrationState()
        }

    override val devices: Flow<List<GlassesDevice>> =
        Wearables.devices.map { list ->
            list.map { item ->
                GlassesDevice(
                    id = item.toString(),
                    name = item.toString(),
                    connected = true,
                )
            }
        }

    override fun initialize() {
        Wearables.initialize(context)
            .onFailure { error, _ ->
                Log.e(TAG, "Failed to initialize DAT SDK: ${error.description}")
            }
    }

    override fun startRegistration() {
        Wearables.startRegistration(context)
    }

    override suspend fun cameraPermission(): CameraPermission {
        return runCatching {
            Wearables.checkPermissionStatus(com.meta.wearable.dat.core.types.Permission.CAMERA)
                .toDomainCameraPermission()
        }.getOrElse {
            CameraPermission.NOT_DETERMINED
        }
    }

    override suspend fun requestCameraPermission(): CameraPermission {
        return runCatching {
            Wearables.requestPermission(com.meta.wearable.dat.core.types.Permission.CAMERA)
                .toDomainCameraPermission()
        }.getOrElse {
            CameraPermission.NOT_DETERMINED
        }
    }

    override fun cameraFrames(): Flow<ByteArray> = callbackFlow {
        val result = Wearables.createSession(AutoDeviceSelector())
        val session = result.getOrNull()
        if (session == null) {
            Log.e(TAG, "Failed to create DAT session")
            close()
            return@callbackFlow
        }

        var camera: Camera? = null
        var streamJob: kotlinx.coroutines.Job? = null

        val errorJob = launch {
            session.errors.collect { err ->
                Log.w(TAG, "DAT session error: ${err.description}")
            }
        }

        val stateJob = launch {
            session.state.collect { state ->
                when (state) {
                    DeviceSessionState.STARTED -> {
                        if (camera == null) {
                            session.addCamera(StreamConfiguration()).fold(
                                onSuccess = { addedCamera ->
                                    camera = addedCamera
                                    streamJob?.cancel()
                                    streamJob = launch {
                                        addedCamera.stream.videoStream.collect { frame ->
                                            frameToJpeg(frame)?.let { jpeg ->
                                                trySend(jpeg)
                                            }
                                        }
                                    }
                                    addedCamera.stream.start().onFailure { error, _ ->
                                        Log.w(TAG, "Failed to start camera stream: ${error.description}")
                                    }
                                },
                                onFailure = { error, _ ->
                                    Log.e(TAG, "Failed to add camera: ${error.description}")
                                },
                            )
                        }
                    }

                    DeviceSessionState.STOPPED -> {
                        streamJob?.cancel()
                        camera?.stop()
                        camera = null
                    }

                    else -> Unit
                }
            }
        }

        session.start()

        awaitClose {
            stateJob.cancel()
            streamJob?.cancel()
            errorJob.cancel()
            try {
                camera?.stop()
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping camera", e)
            }
            session.stop()
        }
    }

    private fun frameToJpeg(frame: Any): ByteArray? {
        if (frame is Bitmap) {
            return frame.toDownscaledJpeg()
        }

        val width = readIntProperty(frame, "getWidth", "width") ?: return null
        val height = readIntProperty(frame, "getHeight", "height") ?: return null
        if (width <= 0 || height <= 0) return null

        val bufferObj = readAnyProperty(frame, "getBuffer", "buffer") ?: return null
        val bytes = when (bufferObj) {
            is ByteArray -> bufferObj
            is ByteBuffer -> {
                val copy = bufferObj.duplicate()
                copy.rewind()
                val arr = ByteArray(copy.remaining())
                copy.get(arr)
                arr
            }
            else -> null
        } ?: return null

        // Try compressed image bytes first (e.g., JPEG/HEVC if configured), then NV21/YUV fallback
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { decoded ->
            return decoded.toDownscaledJpeg()
        }

        val expectedNv21Size = width * height * 3 / 2
        if (bytes.size >= expectedNv21Size) {
            return runCatching {
                val yuv = YuvImage(bytes, ImageFormat.NV21, width, height, null)
                val rawJpeg = ByteArrayOutputStream().use { out ->
                    yuv.compressToJpeg(Rect(0, 0, width, height), JPEG_QUALITY, out)
                    out.toByteArray()
                }
                BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size)?.toDownscaledJpeg()
            }.getOrNull()
        }

        return null
    }

    private fun readAnyProperty(target: Any, getterName: String, propName: String): Any? =
        runCatching {
            target.javaClass.methods.firstOrNull { it.name == getterName && it.parameterCount == 0 }
                ?.invoke(target)
                ?: target.javaClass.fields.firstOrNull { it.name == propName }?.get(target)
        }.getOrNull()

    private fun readIntProperty(target: Any, getterName: String, propName: String): Int? =
        when (val value = readAnyProperty(target, getterName, propName)) {
            is Int -> value
            is Number -> value.toInt()
            else -> null
        }

    private fun Bitmap.toDownscaledJpeg(): ByteArray {
        val longest = maxOf(width, height)
        val scaled = if (longest > MAX_SIDE) {
            val ratio = MAX_SIDE.toFloat() / longest
            Bitmap.createScaledBitmap(
                this,
                (width * ratio).toInt(),
                (height * ratio).toInt(),
                true,
            )
        } else {
            this
        }
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (scaled !== this) scaled.recycle()
            out.toByteArray()
        }
    }

    private fun Any?.toDomainRegistrationState(): RegistrationState {
        val name = this?.toString()?.uppercase().orEmpty()
        return when {
            "REGISTERED" in name && "NOT" !in name -> RegistrationState.REGISTERED
            "REGISTERING" in name -> RegistrationState.REGISTERING
            "NOT_REGISTERED" in name -> RegistrationState.NOT_REGISTERED
            "REVOKED" in name -> RegistrationState.REVOKED
            else -> RegistrationState.UNKNOWN
        }
    }

    private fun Any?.toDomainCameraPermission(): CameraPermission {
        val name = this?.toString()?.uppercase().orEmpty()
        return when {
            "GRANTED" in name -> CameraPermission.GRANTED
            "DENIED" in name -> CameraPermission.DENIED
            else -> CameraPermission.NOT_DETERMINED
        }
    }

    private companion object {
        const val TAG = "RealGlassesBackend"
        const val MAX_SIDE = 768
        const val JPEG_QUALITY = 70
    }
}
