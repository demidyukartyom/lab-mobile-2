package com.example.labcameramodes

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Button
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var modeGroup: RadioGroup
    private var photoUri: Uri? = null

    // 1) Разрешения: камера, уведомления (13+), запись в память (9-)
    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            toast("Без доступа к камере снять фото нельзя")
            return@registerForActivityResult
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            toast("Нужен доступ к памяти, чтобы сохранить фото")
            return@registerForActivityResult
        }
        openCamera()
    }

    // Результат съёмки: камера уже записала файл по URI из медиатеки
    private val takePicture = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = photoUri ?: return@registerForActivityResult
        if (success) {
            processAndShow(uri, selectedMode())
        } else {
            // Съёмку отменили — удаляем пустую запись из медиатеки
            contentResolver.delete(uri, null, null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imageView = findViewById(R.id.imageView)
        modeGroup = findViewById(R.id.modeGroup)
        photoUri = savedInstanceState?.getString(STATE_PHOTO_URI)?.let(Uri::parse)

        createNotificationChannel()

        findViewById<Button>(R.id.btnPhoto).setOnClickListener {
            val missing = requiredPermissions()
            if (missing.isEmpty()) openCamera() else requestPermissions.launch(missing)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PHOTO_URI, photoUri?.toString())
    }

    // ---------- Разрешения ----------

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.CAMERA)) {
            list += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            list += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        return list.toTypedArray()
    }

    // ---------- 2) Камера и сохранение в медиатеку ----------

    private fun openCamera() {
        val uri = createImageUri()
        if (uri == null) {
            toast("Не удалось создать файл в медиатеке")
            return
        }
        photoUri = uri
        try {
            takePicture.launch(uri)
        } catch (e: ActivityNotFoundException) {
            contentResolver.delete(uri, null, null)
            toast("На устройстве нет приложения камеры")
        }
    }

    @Suppress("DEPRECATION")
    private fun createImageUri(): Uri? {
        val name = "photo_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10+: папка Pictures/LabCameraModes, разрешение на память не нужно
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LabCameraModes")
            } else {
                // Android 7-9: без RELATIVE_PATH нужен явный путь и WRITE_EXTERNAL_STORAGE
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "LabCameraModes"
                )
                dir.mkdirs()
                put(MediaStore.Images.Media.DATA, File(dir, name).absolutePath)
            }
        }
        return contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }

    // ---------- 3) Обработка снимка ----------

    private fun selectedMode(): Mode =
        if (modeGroup.checkedRadioButtonId == R.id.modeBlur) Mode.BLUR else Mode.GRAYSCALE

    private fun processAndShow(uri: Uri, mode: Mode) {
        Thread {
            val result = runCatching { processPhoto(uri, mode) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result == null) {
                    toast("Не удалось обработать снимок")
                    return@runOnUiThread
                }
                imageView.setImageBitmap(result)
                showNotification(uri, mode)
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun processPhoto(uri: Uri, mode: Mode): Bitmap? {
        val source = loadUprightBitmap(uri) ?: return null

        val processed = when (mode) {
            Mode.GRAYSCALE -> toGrayscale(source)
            Mode.BLUR -> blur(source)
        }

        val saved = contentResolver.openOutputStream(uri, "wt")?.use { output ->
            processed.compress(Bitmap.CompressFormat.JPEG, 95, output)
        } ?: false
        if (!saved) {
            processed.recycle()
            return null
        }

        // Пиксели уже развёрнуты, поэтому сбрасываем ориентацию в самой записи медиатеки
        try {
            contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Images.Media.ORIENTATION, 0) },
                null,
                null
            )
        } catch (_: Exception) {
            // На некоторых прошивках колонки ORIENTATION может не быть — не критично
        }

        return processed
    }

    /**
     * Декодирует JPEG и сразу разворачивает пиксели по EXIF.
     *
     * Именно из-за этого в старой версии вертикальные фото выглядели повёрнутыми:
     * BitmapFactory не учитывает EXIF, а Bitmap.compress при пересохранении
     * не пишет тег ориентации — в итоге повёрнутые пиксели оставались навсегда.
     */
    private fun loadUprightBitmap(uri: Uri): Bitmap? {
        val orientation = readExifOrientation(uri)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > MAX_IMAGE_SIZE ||
            bounds.outHeight / sample > MAX_IMAGE_SIZE
        ) {
            sample *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: return null

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
        }

        val upright = if (matrix.isIdentity) {
            decoded
        } else {
            Bitmap.createBitmap(
                decoded, 0, 0, decoded.width, decoded.height, matrix, true
            ).also {
                if (it !== decoded) decoded.recycle()
            }
        }

        if (upright.isMutable) return upright
        val mutable = upright.copy(Bitmap.Config.ARGB_8888, true)
        upright.recycle()
        return mutable
    }

    private fun readExifOrientation(uri: Uri): Int = try {
        contentResolver.openInputStream(uri)?.use { input ->
            ExifInterface(input).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun toGrayscale(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        }
        Canvas(output).drawBitmap(source, 0f, 0f, paint)
        source.recycle()
        return output
    }

    /**
     * Простой блюр без сторонних библиотек:
     * уменьшаем снимок, затем растягиваем обратно с билинейной фильтрацией.
     */
    private fun blur(source: Bitmap): Bitmap {
        val smallWidth = max(1, source.width / BLUR_DIVIDER)
        val smallHeight = max(1, source.height / BLUR_DIVIDER)
        val small = Bitmap.createScaledBitmap(source, smallWidth, smallHeight, true)
        val blurred = Bitmap.createScaledBitmap(small, source.width, source.height, true)
        if (small !== source) small.recycle()
        source.recycle()
        return blurred
    }

    // ---------- 4) Уведомление о результате ----------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Обработка фото",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Результат обработки снимка"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    @SuppressLint("MissingPermission")
    private fun showNotification(uri: Uri, mode: Mode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return
        }

        val text = when (mode) {
            Mode.GRAYSCALE -> "Снимок обработан: чёрно-белый фильтр"
            Mode.BLUR -> "Снимок обработан: блюр"
        }

        // По нажатию на уведомление открываем готовый снимок
        val openPhoto = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/jpeg")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openPhoto,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_camera)
            .setContentTitle("Фото готово")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()

        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Разрешение могли отозвать между проверкой и вызовом
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private enum class Mode { GRAYSCALE, BLUR }

    companion object {
        private const val CHANNEL_ID = "photo_process_channel"
        private const val NOTIFICATION_ID = 1
        private const val MAX_IMAGE_SIZE = 1600
        private const val BLUR_DIVIDER = 12
        private const val STATE_PHOTO_URI = "state_photo_uri"
    }
}
