package com.avx.s21ultracam

import android.graphics.Bitmap
import android.net.Uri
import java.util.concurrent.atomic.AtomicLong

/** Session-level processing queue for the in-app gallery. */
enum class GalleryJobState { PROCESSING, COMPLETED, FAILED }

data class GalleryJob(
    val id: Long,
    val lensLabel: String,
    val modeLabel: String,
    val createdAtMillis: Long,
    val progress: Int,
    val stage: String,
    val state: GalleryJobState,
    val thumbnail: Bitmap?,
    val photoUri: Uri? = null,
    val resultLabel: String? = null
)

object ProcessingGalleryStore {
    private val ids = AtomicLong(1L)
    private val jobs = mutableListOf<GalleryJob>()
    private const val MAX_ITEMS = 20

    @Synchronized
    fun create(lensLabel: String, modeLabel: String, thumbnail: Bitmap?): Long {
        val id = ids.getAndIncrement()
        jobs.add(
            0,
            GalleryJob(
                id = id,
                lensLabel = lensLabel,
                modeLabel = modeLabel,
                createdAtMillis = System.currentTimeMillis(),
                progress = 0,
                stage = "Подготовка кадров",
                state = GalleryJobState.PROCESSING,
                thumbnail = thumbnail
            )
        )
        while (jobs.size > MAX_ITEMS) jobs.removeAt(jobs.lastIndex)
        return id
    }

    @Synchronized
    fun update(id: Long, progress: Int, stage: String) {
        val index = jobs.indexOfFirst { it.id == id }
        if (index < 0) return
        val old = jobs[index]
        if (old.state != GalleryJobState.PROCESSING) return
        jobs[index] = old.copy(
            progress = progress.coerceIn(0, 99),
            stage = stage.ifBlank { old.stage }
        )
    }

    @Synchronized
    fun complete(id: Long, label: String, uri: Uri? = null, finalThumbnail: Bitmap? = null) {
        val index = jobs.indexOfFirst { it.id == id }
        if (index < 0) return
        jobs[index] = jobs[index].copy(
            progress = 100,
            stage = "Готово",
            state = GalleryJobState.COMPLETED,
            photoUri = uri ?: jobs[index].photoUri,
            thumbnail = finalThumbnail ?: jobs[index].thumbnail,
            resultLabel = label
        )
    }


    @Synchronized
    fun updateThumbnail(id: Long, thumbnail: Bitmap?) {
        if (thumbnail == null) return
        val index = jobs.indexOfFirst { it.id == id }
        if (index < 0) return
        jobs[index] = jobs[index].copy(thumbnail = thumbnail)
    }

    @Synchronized
    fun fail(id: Long, reason: String) {
        val index = jobs.indexOfFirst { it.id == id }
        if (index < 0) return
        jobs[index] = jobs[index].copy(
            stage = reason,
            state = GalleryJobState.FAILED
        )
    }

    @Synchronized
    fun snapshot(): List<GalleryJob> = jobs.toList()
}
