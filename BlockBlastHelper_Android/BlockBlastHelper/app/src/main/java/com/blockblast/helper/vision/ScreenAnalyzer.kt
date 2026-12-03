package com.blockblast.helper.vision

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import com.blockblast.helper.model.BlockShape
import com.blockblast.helper.model.BoardCalibration
import com.blockblast.helper.model.CellOffset
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 27장의 실제 Block Blast 테마를 기반으로 상대 색차, 5점 다수결 셀 샘플링,
 * 그림자 필터링, 그리고 화면 캡처 기반 자동 보드 영역 탐색을 수행하는 화면 인식기.
 */
class ScreenAnalyzer {

    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun autoCalibrateBoard(bitmap: Bitmap): BoardCalibration? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 200 || h < 400) return null

        val bgRList = ArrayList<Int>()
        val bgGList = ArrayList<Int>()
        val bgBList = ArrayList<Int>()
        val sampleY = (h * 0.17f).toInt().coerceIn(0, h - 1)
        for (x in (w * 0.12f).toInt() until (w * 0.88f).toInt() step 6) {
            addRgb(bitmap.getPixel(x, sampleY), bgRList, bgGList, bgBList)
        }
        val bgR = medianOf(bgRList)
        val bgG = medianOf(bgGList)
        val bgB = medianOf(bgBList)

        val yStart = (h * 0.15f).toInt()
        val yEnd = (h * 0.75f).toInt()
        val xLeftScan = (w * 0.15f).toInt()
        val xRightScan = (w * 0.85f).toInt()

        var bestRunStart = -1
        var bestRunEnd = -1
        var curStart = -1

        for (y in yStart until yEnd step 2) {
            var diffCount = 0
            var total = 0
            for (x in xLeftScan until xRightScan step 8) {
                val px = bitmap.getPixel(x, y)
                if (colorDist(px, bgR, bgG, bgB) > 28.0) {
                    diffCount++
                }
                total++
            }
            val isBoardRow = total > 0 && (diffCount.toFloat() / total) >= 0.60f
            if (isBoardRow) {
                if (curStart == -1) curStart = y
                if (y - curStart > bestRunEnd - bestRunStart) {
                    bestRunStart = curStart
                    bestRunEnd = y
                }
            } else {
                curStart = -1
            }
        }

        if (bestRunStart == -1 || bestRunEnd - bestRunStart < w * 0.65f) {
            return null
        }

        val probeYs = listOf(
            bestRunStart + ((bestRunEnd - bestRunStart) * 0.25f).toInt(),
            bestRunStart + ((bestRunEnd - bestRunStart) * 0.50f).toInt(),
            bestRunStart + ((bestRunEnd - bestRunStart) * 0.75f).toInt()
        )
        val leftCandidates = ArrayList<Int>(3)
        val rightCandidates = ArrayList<Int>(3)

        for (py in probeYs) {
            var lFound = -1
            var rFound = -1
            for (x in 0 until w / 2 step 2) {
                if (colorDist(bitmap.getPixel(x, py), bgR, bgG, bgB) > 28.0) {
                    lFound = x
                    break
                }
            }
            for (x in w - 1 downTo w / 2 step 2) {
                if (colorDist(bitmap.getPixel(x, py), bgR, bgG, bgB) > 28.0) {
                    rFound = x
                    break
                }
            }
            if (lFound != -1 && rFound != -1 && rFound > lFound) {
                leftCandidates.add(lFound)
                rightCandidates.add(rFound)
            }
        }

        if (leftCandidates.isEmpty()) return null

        val boardLeft = medianOf(leftCandidates).toFloat()
        val boardRight = medianOf(rightCandidates).toFloat()
        val boardWidth = boardRight - boardLeft
        val boardHeight = (bestRunEnd - bestRunStart).toFloat()

        if (boardWidth < w * 0.72f || boardWidth > w * 0.98f) return null
        if (abs(boardWidth - boardHeight) / boardWidth > 0.14f) return null

        val boardSize = (boardWidth + boardHeight) / 2f
        val centeredLeft = ((boardLeft + boardRight) / 2f) - boardSize / 2f
        val boardTop = bestRunStart.toFloat()
        val boardRect = RectF(centeredLeft, boardTop, centeredLeft + boardSize, boardTop + boardSize)

        val slotTop = boardRect.bottom + h * 0.050f
        val slotBottom = (slotTop + h * 0.165f).coerceAtMost(h * 0.92f)
        val slotMargin = centeredLeft.coerceAtLeast(w * 0.03f)
        val slotAreaW = (w - slotMargin * 2f).coerceAtLeast(w * 0.6f)
        val eachSlotW = slotAreaW / 3f
        val slots = (0 until 3).map { i ->
            RectF(
                slotMargin + i * eachSlotW,
                slotTop,
                slotMargin + (i + 1) * eachSlotW,
                slotBottom
            )
        }

        val scoreTop = (boardRect.top - h * 0.13f).coerceAtLeast(0f)
        val scoreBottom = (boardRect.top - h * 0.02f).coerceAtLeast(scoreTop + 10f)
        val scoreRect = RectF(w * 0.20f, scoreTop, w * 0.80f, scoreBottom)

        return BoardCalibration(boardRect, slots, scoreRect)
    }

    /**
     * 각 셀 내부 5개 지점을 샘플링하여 콤보 텍스트("Good!", "X4")나 반짝임 이펙트에 의한 오인식을 방지.
     */
    fun extractBoardGrid(bitmap: Bitmap, calibration: BoardCalibration): Array<BooleanArray> {
        val grid = Array(8) { BooleanArray(8) }
        val rect = calibration.boardRect
        val cellW = rect.width() / 8f
        val cellH = rect.height() / 8f
        val dx = cellW * 0.20f
        val dy = cellH * 0.20f

        val cellMedianRgb = Array(64) { IntArray(3) }
        val lums = FloatArray(64)

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val cx = rect.left + (c + 0.5f) * cellW
                val cy = rect.top + (r + 0.5f) * cellH

                val pts = arrayOf(
                    cx to cy,
                    (cx - dx) to (cy - dy),
                    (cx + dx) to (cy - dy),
                    (cx - dx) to (cy + dy),
                    (cx + dx) to (cy + dy)
                )
                val rs = ArrayList<Int>(5)
                val gs = ArrayList<Int>(5)
                val bs = ArrayList<Int>(5)
                for ((pxF, pyF) in pts) {
                    val px = bitmap.getPixel(
                        pxF.toInt().coerceIn(0, bitmap.width - 1),
                        pyF.toInt().coerceIn(0, bitmap.height - 1)
                    )
                    rs.add(Color.red(px))
                    gs.add(Color.green(px))
                    bs.add(Color.blue(px))
                }
                val mr = medianOf(rs)
                val mg = medianOf(gs)
                val mb = medianOf(bs)
                cellMedianRgb[idx][0] = mr
                cellMedianRgb[idx][1] = mg
                cellMedianRgb[idx][2] = mb
                lums[idx] = (mr + mg + mb) / 3f
            }
        }

        // 보드가 90% 가까이 차 있어도 안전하도록 가장 어두운 6개 셀을 빈 칸 기준색으로 채택
        val sortedIndices = (0 until 64).sortedBy { lums[it] }
        val emptySampleCount = 6
        val refR = medianOf(sortedIndices.take(emptySampleCount).map { cellMedianRgb[it][0] })
        val refG = medianOf(sortedIndices.take(emptySampleCount).map { cellMedianRgb[it][1] })
        val refB = medianOf(sortedIndices.take(emptySampleCount).map { cellMedianRgb[it][2] })

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val dr = cellMedianRgb[idx][0] - refR
                val dg = cellMedianRgb[idx][1] - refG
                val db = cellMedianRgb[idx][2] - refB
                val dist = sqrt((dr * dr + dg * dg + db * db).toDouble())
                grid[r][c] = dist > 32.0
            }
        }
        return grid
    }

    fun extractAvailableBlocks(
        bitmap: Bitmap,
        calibration: BoardCalibration
    ): Map<Int, BlockShape> {
        val result = mutableMapOf<Int, BlockShape>()
        val miniCellSize = calibration.boardCellSize * 0.435f
        calibration.slotRects.forEachIndexed { slotIndex, slotRect ->
            val shape = detectBlockInSlot(bitmap, slotRect, miniCellSize)
            if (shape != null && shape.cells.isNotEmpty()) {
                result[slotIndex] = shape
            }
        }
        return result
    }

    private fun detectBlockInSlot(
        bitmap: Bitmap,
        slotRect: RectF,
        miniCellSize: Float
    ): BlockShape? {
        val left = slotRect.left.toInt().coerceIn(0, bitmap.width - 1)
        val top = slotRect.top.toInt().coerceIn(0, bitmap.height - 1)
        val right = slotRect.right.toInt().coerceIn(left + 1, bitmap.width)
        val bottom = slotRect.bottom.toInt().coerceIn(top + 1, bitmap.height)

        val w = right - left
        val h = bottom - top
        if (w <= 4 || h <= 4) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, left, top, w, h)

        val edgeR = ArrayList<Int>(w * 2 + h * 2)
        val edgeG = ArrayList<Int>(w * 2 + h * 2)
        val edgeB = ArrayList<Int>(w * 2 + h * 2)

        for (x in 0 until w) {
            addRgb(pixels[x], edgeR, edgeG, edgeB)
            addRgb(pixels[(h - 1) * w + x], edgeR, edgeG, edgeB)
        }
        for (y in 0 until h) {
            addRgb(pixels[y * w], edgeR, edgeG, edgeB)
            addRgb(pixels[y * w + (w - 1)], edgeR, edgeG, edgeB)
        }

        val bgR = medianOf(edgeR)
        val bgG = medianOf(edgeG)
        val bgB = medianOf(edgeB)

        val mask = BooleanArray(w * h)
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        var fgCount = 0

        for (y in 0 until h) {
            for (x in 0 until w) {
                val px = pixels[y * w + x]
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)

                val dr = r - bgR
                val dg = g - bgG
                val db = b - bgB
                val dist = sqrt((dr * dr + dg * dg + db * db).toDouble())

                val isShadow = (r < bgR - 8) && (g < bgG - 8) && (b < bgB - 8) && (dist < 55.0)
                if (dist > 21.0 && !isShadow) {
                    mask[y * w + x] = true
                    fgCount++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (fgCount < 20 || maxX < minX || maxY < minY) return null

        val bw = (maxX - minX + 1).toFloat()
        val bh = (maxY - minY + 1).toFloat()
        val cols = (bw / miniCellSize).roundToInt().coerceIn(1, 5)
        val rows = (bh / miniCellSize).roundToInt().coerceIn(1, 5)

        val cellW = bw / cols
        val cellH = bh / rows
        val cells = mutableListOf<CellOffset>()

        for (rr in 0 until rows) {
            for (cc in 0 until cols) {
                val cy = (minY + (rr + 0.5f) * cellH).toInt().coerceIn(0, h - 1)
                val cx = (minX + (cc + 0.5f) * cellW).toInt().coerceIn(0, w - 1)

                var hit = 0
                var total = 0
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val ny = (cy + dy).coerceIn(0, h - 1)
                        val nx = (cx + dx).coerceIn(0, w - 1)
                        total++
                        if (mask[ny * w + nx]) hit++
                    }
                }
                if (hit.toFloat() / total >= 0.28f) {
                    cells.add(CellOffset(rr, cc))
                }
            }
        }

        if (cells.isEmpty()) return null
        return BlockShape(cells).normalized()
    }

    suspend fun extractScore(bitmap: Bitmap, calibration: BoardCalibration): Int? {
        val sRect = calibration.scoreRect
        val cropRect = Rect(
            sRect.left.toInt().coerceAtLeast(0),
            sRect.top.toInt().coerceAtLeast(0),
            sRect.right.toInt().coerceAtMost(bitmap.width),
            sRect.bottom.toInt().coerceAtMost(bitmap.height)
        )
        if (cropRect.width() <= 0 || cropRect.height() <= 0) return null

        val cropped = Bitmap.createBitmap(
            bitmap,
            cropRect.left,
            cropRect.top,
            cropRect.width(),
            cropRect.height()
        )
        val inputImage = InputImage.fromBitmap(cropped, 0)

        return suspendCoroutine { cont ->
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val digits = visionText.text
                        .replace(",", "")
                        .replace(" ", "")
                        .filter { it.isDigit() }
                    cont.resume(digits.toIntOrNull())
                }
                .addOnFailureListener {
                    cont.resume(null)
                }
                .addOnCompleteListener {
                    cropped.recycle()
                }
        }
    }

    private fun colorDist(px: Int, refR: Int, refG: Int, refB: Int): Double {
        val dr = Color.red(px) - refR
        val dg = Color.green(px) - refG
        val db = Color.blue(px) - refB
        return sqrt((dr * dr + dg * dg + db * db).toDouble())
    }

    private fun addRgb(px: Int, rList: MutableList<Int>, gList: MutableList<Int>, bList: MutableList<Int>) {
        rList.add(Color.red(px))
        gList.add(Color.green(px))
        bList.add(Color.blue(px))
    }

    private fun medianOf(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
