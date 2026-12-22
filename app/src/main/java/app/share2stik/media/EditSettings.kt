package app.share2stik.media

import org.json.JSONObject

/**
 * What the editor needs to reopen a sticker as it was made. Stored as JSON on the sticker
 * (`project.settings` in packs.json); times are seconds in the stored source file, crops are
 * fractions of the frame, so a smaller copy of the video gives the same picture.
 */
data class EditSettings(
    /** The picture's file in the source folder for a photo sticker; null = made from a video. */
    val photo: String? = null,
    /** False only for a photo sticker without sound (then [start] and [end] are 0). */
    val hasSound: Boolean = true,
    val start: Double = 0.0,
    val end: Double = 0.0,
    val frame: Double = 0.0,
    val crop: Crop = Crop(),
    val animated: Boolean = false,
    /** The chosen Smooth ↔ Sharp stop, as fps (the list of stops may change). */
    val fps: Int = AnimatedSticker.FPS_STOPS.first(),
    val removeBg: Boolean = false,
    val cutModel: CutModel = CutModel.PERSON,
    /** The white border of a normal sticker. */
    val outline: Boolean = false,
    /** Where the stored file starts in the original video, so the editor can show the original's times. */
    val origin: Double = 0.0,
    /** The words on the sticker. */
    val caption: Caption = Caption(),
) {
    val motionStop: Int
        get() = AnimatedSticker.FPS_STOPS.indices.minBy { kotlin.math.abs(AnimatedSticker.FPS_STOPS[it] - fps) }

    /** The same settings for a file that starts [offset] seconds into this one's. */
    fun shifted(offset: Double) = copy(
        start = (start - offset).coerceAtLeast(0.0), end = (end - offset).coerceAtLeast(0.0), frame = (frame - offset).coerceAtLeast(0.0),
        origin = origin + offset,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("v", 1)
        .put("kind", if (photo != null) "photo" else "video")
        .put("photo", photo ?: JSONObject.NULL)
        .put("has_sound", hasSound)
        .put("start_s", start).put("end_s", end).put("frame_s", frame)
        .put("crop", JSONObject()
            .put("aspect", crop.aspect.name)
            .put("cx", crop.cx.toDouble()).put("cy", crop.cy.toDouble()).put("scale", crop.scale.toDouble())
            .apply { crop.free?.let { put("free", it.toDouble()) } })
        .put("animated", animated).put("fps", fps)
        .put("remove_bg", removeBg).put("cut_model", cutModel.name)
        .put("outline", outline).put("origin_s", origin)
        .apply { caption.toJson()?.let { put("caption", it) } }

    companion object {
        private val PHOTO_NAME = Regex("photo_\\d{1,3}\\.(jpg|png|webp)")

        /** Reads what [toJson] wrote; anything missing or out of range falls back to a default. */
        fun fromJson(o: JSONObject): EditSettings {
            val d = EditSettings()
            fun num(j: JSONObject?, k: String, def: Double) = j?.optDouble(k, def)?.takeIf { it.isFinite() } ?: def
            val c = o.optJSONObject("crop")
            fun frac(k: String, def: Float) = num(c, k, def.toDouble()).toFloat().coerceIn(0f, 1f)
            val start = num(o, "start_s", 0.0).coerceAtLeast(0.0)
            val photo = o.optString("photo").takeIf { !o.isNull("photo") && PHOTO_NAME.matches(it) }
            return EditSettings(
                photo = photo,
                hasSound = o.optBoolean("has_sound", true),
                start = start,
                end = num(o, "end_s", start).coerceAtLeast(start),
                frame = num(o, "frame_s", start).coerceAtLeast(0.0),
                crop = Crop(
                    Aspect.entries.firstOrNull { it.name == c?.optString("aspect") } ?: Aspect.SQUARE,
                    frac("cx", d.crop.cx), frac("cy", d.crop.cy), frac("scale", 1f).coerceAtLeast(Crop.MIN_SCALE),
                    num(c, "free", 0.0).toFloat().takeIf { it in 0.05f..20f },
                ),
                animated = photo == null && o.optBoolean("animated"),
                fps = o.optInt("fps", d.fps),
                removeBg = o.optBoolean("remove_bg"),
                cutModel = CutModel.entries.firstOrNull { it.name == o.optString("cut_model") } ?: d.cutModel,
                outline = o.optBoolean("outline", true), // every sticker had it before it was a choice
                origin = num(o, "origin_s", 0.0).coerceAtLeast(0.0),
                caption = Caption.fromJson(o.optJSONObject("caption")),
            )
        }
    }
}

/**
 * What a sticker without an edit project still tells about its making: its `encode` record has
 * held the crop since stickers could be cropped, and a still's frame time. The clip's range isn't
 * there; [Core.matchSound] finds it. [frame] is in the time of the file it was made from.
 */
data class OldMake(val crop: Crop?, val frame: Double?, val fps: Int?) {
    companion object {
        private val CROP = Regex("""^Crop\(aspect=(\w+), cx=([\d.Ee-]+), cy=([\d.Ee-]+), scale=([\d.Ee-]+)(?:, free=(null|[\d.Ee-]+))?\)$""")

        fun parseCrop(text: String?): Crop? {
            val g = CROP.find(text ?: return null)?.groupValues ?: return null
            val aspect = Aspect.entries.firstOrNull { it.name == g[1] } ?: return null
            fun frac(i: Int) = g[i].toFloatOrNull()?.takeIf { it in 0f..1f }
            return Crop(aspect, frac(2) ?: return null, frac(3) ?: return null, (frac(4) ?: return null).coerceAtLeast(Crop.MIN_SCALE),
                g[5].toFloatOrNull()?.takeIf { it in 0.05f..20f })
        }

        fun of(encode: JSONObject?) = OldMake(
            parseCrop(encode?.optString("crop")),
            encode?.optDouble("frame_s")?.takeIf { it.isFinite() && it >= 0 },
            encode?.optInt("fps")?.takeIf { it > 0 },
        )
    }
}
