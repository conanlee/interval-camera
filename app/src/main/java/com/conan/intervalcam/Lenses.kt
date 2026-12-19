package com.conan.intervalcam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import kotlin.math.ceil
import kotlin.math.hypot

/** 四顆鏡頭：符號＝後鏡頭實心圓（大廣角、中一般、小長焦），前鏡頭空心圓 */
enum class Lens(val displayName: String, val icon: Int, val widgetIcon: Int) {
    WIDE("廣角", R.drawable.ic_lens_wide, R.drawable.ic_w_wide),
    MAIN("一般", R.drawable.ic_lens_main, R.drawable.ic_w_main),
    TELE("長焦", R.drawable.ic_lens_tele, R.drawable.ic_w_tele),
    FRONT("前鏡頭", R.drawable.ic_lens_front, R.drawable.ic_w_front)
}

/** 要開哪個 cameraId，開了之後設多少倍（用倍數切到廣角／長焦的實體鏡頭） */
data class LensTarget(val cameraId: String, val zoom: Float)

/**
 * 找出每顆按鈕對應的鏡頭。
 * 很多手機（例如 Pixel）後面只開放一個「邏輯鏡頭」，廣角、長焦要靠倍數切換：
 *  - 廣角 = 最小倍數（< 1，例如 0.5x、0.6x）
 *  - 長焦 = 長焦實體鏡頭的等效焦距 ÷ 主鏡頭等效焦距，往上取到 0.5 的倍數（例如 5x）
 * 有些手機會把廣角／長焦當成獨立鏡頭開放，那就直接用那顆。
 * 都找不到就回傳 null，按鈕會變暗。
 */
object Lenses {

    fun resolve(ctx: Context, lens: Lens): LensTarget? = try {
        resolveInner(ctx, lens)
    } catch (_: Exception) {
        null
    }

    private fun resolveInner(ctx: Context, lens: Lens): LensTarget? {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val ids = cm.cameraIdList.toList()
        fun ch(id: String) = cm.getCameraCharacteristics(id)
        fun facing(id: String) = ch(id).get(CameraCharacteristics.LENS_FACING)

        if (lens == Lens.FRONT) {
            return ids.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_FRONT }
                ?.let { LensTarget(it, 1f) }
        }

        val backs = ids.filter { facing(it) == CameraCharacteristics.LENS_FACING_BACK }
        val main = backs.firstOrNull() ?: return null
        if (lens == Lens.MAIN) return LensTarget(main, 1f)

        val mainCh = ch(main)
        val mainEq = equivFocal(mainCh) ?: return null
        val zoomRange = if (Build.VERSION.SDK_INT >= 30)
            mainCh.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
        val physical = if (Build.VERSION.SDK_INT >= 28) mainCh.physicalCameraIds.toList() else emptyList()
        val others = backs.drop(1).mapNotNull { id -> equivFocal(ch(id))?.let { id to it } }

        return when (lens) {
            Lens.WIDE -> {
                if (zoomRange != null && zoomRange.lower < 0.95f) LensTarget(main, zoomRange.lower)
                else others.filter { it.second < mainEq * 0.8f }.minByOrNull { it.second }
                    ?.let { LensTarget(it.first, 1f) }
            }
            Lens.TELE -> {
                val teleEq = physical.mapNotNull { runCatching { equivFocal(ch(it)) }.getOrNull() }
                    .filter { it > mainEq * 1.5f }.minOrNull()
                if (teleEq != null && zoomRange != null) {
                    val ratio = (ceil(teleEq / mainEq * 2f) / 2f).coerceAtMost(zoomRange.upper)
                    LensTarget(main, ratio)
                } else others.filter { it.second > mainEq * 1.5f }.minByOrNull { it.second }
                    ?.let { LensTarget(it.first, 1f) }
            }
            else -> null
        }
    }

    /** 35mm 等效焦距 = 焦距 × 43.27 ÷ 感光元件對角線 */
    private fun equivFocal(c: CameraCharacteristics): Float? {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val diag = hypot(size.width, size.height)
        if (diag <= 0f) return null
        return focal * 43.27f / diag
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun selectorFor(cameraId: String): CameraSelector =
        CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId } }
            .build()
}
