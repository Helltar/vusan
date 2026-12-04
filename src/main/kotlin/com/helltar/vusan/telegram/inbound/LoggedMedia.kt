package com.helltar.vusan.telegram.inbound

import com.helltar.vusan.agent.grouplog.LoggedFiles
import com.helltar.vusan.common.sanitizeFilename
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.AttachedFileKind
import com.helltar.vusan.request.attachedFileKindOf
import com.helltar.vusan.request.isAnimationFile
import com.helltar.vusan.telegram.downloadFileBytes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.stickers.Sticker
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * What the group log keeps of a message's file: enough to fetch it again by its `file_id` and hand it to a tool
 * as the same kind of file a fresh message would make. Written into the log as short JSON, which nothing outside
 * this adapter reads.
 */
@Serializable
internal data class LoggedMedia(
    @SerialName("f") val fileId: String,
    @SerialName("n") val name: String,
    @SerialName("k") val kind: AttachedFileKind,
    @SerialName("m") val mimeType: String? = null,
    @SerialName("s") val sizeBytes: Long? = null,
    @SerialName("d") val seconds: Int? = null,
    @SerialName("t") val thumbnailFileId: String? = null,
    @SerialName("a") val animation: Boolean = false,
) {

    fun encode(): String = JSON.encodeToString(serializer(), this)

    fun toAttachedFile(client: TelegramClient, caption: String?, keepReading: suspend (String) -> Unit): AttachedFile {
        val video = kind == AttachedFileKind.VIDEO

        return AttachedFile(
            name = name,
            fileSizeBytes = sizeBytes,
            mimeType = mimeType,
            kind = kind,
            caption = caption,
            durationSeconds = seconds.takeIf { video },
            loadThumbnailBytes = thumbnailFileId?.takeIf { video }?.let { id -> suspend { client.downloadFileBytes(id) } },
            isAnimation = animation && video,
            keepReading = keepReading,
            loadBytes = { client.downloadFileBytes(fileId) },
        )
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        fun decodeOrNull(text: String): LoggedMedia? = runCatching { JSON.decodeFromString(serializer(), text) }.getOrNull()
    }
}

/** The group log's files, fetched again from telegram by the `file_id` the log kept. */
internal class TelegramLoggedFiles(private val client: TelegramClient) : LoggedFiles {

    override fun fileOf(media: String, caption: String?, keepReading: suspend (String) -> Unit): AttachedFile? =
        LoggedMedia.decodeOrNull(media)?.toAttachedFile(client, caption, keepReading)
}

/**
 * The file of [this] message as the log keeps it, or `null` for a message without one. Every kind a person
 * sends is kept, voices and stickers included, since any of them may be asked about later. Gif messages carry
 * both `animation` and `document`, so the animation is matched first.
 */
internal fun Message.loggedMediaOrNull(): LoggedMedia? {
    val photo = photo?.biggestOrNull()

    return when {
        photo != null ->
            LoggedMedia(photo.fileId, "photo-${photo.fileUniqueId}.jpg", AttachedFileKind.IMAGE, "image/jpeg", photo.fileSize?.toLong())

        animation != null ->
            animation.let {
                LoggedMedia(
                    it.fileId, it.fileName.orName("animation-${it.fileUniqueId}.mp4"), AttachedFileKind.VIDEO,
                    it.mimeType ?: VIDEO_MIME_TYPE, it.fileSize, it.duration, it.thumbnail?.fileId, animation = true,
                )
            }

        video != null ->
            video.let {
                LoggedMedia(
                    it.fileId, it.fileName.orName("video-${it.fileUniqueId}.mp4"), AttachedFileKind.VIDEO,
                    it.mimeType ?: VIDEO_MIME_TYPE, it.fileSize, it.duration, it.thumbnail?.fileId,
                )
            }

        videoNote != null ->
            videoNote.let {
                LoggedMedia(
                    it.fileId, "video-note-${it.fileUniqueId}.mp4", AttachedFileKind.VIDEO, VIDEO_MIME_TYPE,
                    it.fileSize?.toLong(), it.duration, it.thumbnail?.fileId,
                )
            }

        voice != null ->
            voice.let { LoggedMedia(it.fileId, "voice-${it.fileUniqueId}.ogg", AttachedFileKind.OTHER, it.mimeType ?: "audio/ogg", it.fileSize) }

        audio != null ->
            audio.let { LoggedMedia(it.fileId, it.fileName.orName("audio-${it.fileUniqueId}.mp3"), AttachedFileKind.OTHER, it.mimeType, it.fileSize) }

        sticker != null -> sticker.let { LoggedMedia(it.fileId, it.stickerFileName(), it.stickerKind(), sizeBytes = it.fileSize?.toLong()) }

        document != null ->
            document.let {
                val name = it.fileName.orName("file-${it.fileUniqueId}")
                val kind = attachedFileKindOf(name, it.mimeType)

                LoggedMedia(
                    it.fileId, name, kind, it.mimeType, it.fileSize,
                    thumbnailFileId = it.thumbnail?.fileId.takeIf { kind == AttachedFileKind.VIDEO },
                    animation = kind == AttachedFileKind.VIDEO && isAnimationFile(name, it.mimeType),
                )
            }

        else -> null
    }
}

// a still sticker is a picture to look at, a video one a clip, an animated one only a file
private fun Sticker.stickerKind(): AttachedFileKind =
    when {
        isVideo == true -> AttachedFileKind.VIDEO
        isAnimated == true -> AttachedFileKind.OTHER
        else -> AttachedFileKind.IMAGE
    }

private fun Sticker.stickerFileName(): String =
    when {
        isVideo == true -> "sticker-$fileUniqueId.webm"
        isAnimated == true -> "sticker-$fileUniqueId.tgs"
        else -> "sticker-$fileUniqueId.webp"
    }

private fun String?.orName(fallback: String): String = this?.sanitizeFilename()?.takeIf { it.isNotBlank() } ?: fallback

private const val VIDEO_MIME_TYPE = "video/mp4"
