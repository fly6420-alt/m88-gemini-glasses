package com.m88.gemini.util

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 대화 기록을 기기에 남겨 앱을 다시 켜도 최근 대화를 볼 수 있게 한다.
 * 한 줄에 `시각\t말한사람\t내용` 형식으로 저장한다(탭/줄바꿈은 공백으로 바꾼다).
 */
class ConversationStore(context: Context) {

    companion object {
        private const val TAG = "ConversationStore"
        private const val FILE_NAME = "conversation.log"
        private const val MAX_LINES = 400
    }

    private val file = File(context.filesDir, FILE_NAME)

    data class Row(val time: String, val tag: String, val text: String)

    fun append(time: String, tag: String, text: String) {
        val line = time + "\t" + tag + "\t" + sanitize(text)
        runCatching {
            file.appendText(line + "\n", Charsets.UTF_8)
            trimIfNeeded()
        }.onFailure { Log.w(TAG, "대화 기록 저장 실패", it) }
    }

    fun loadLast(limit: Int = 120): List<Row> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8)
                .mapNotNull(::parse)
                .takeLast(limit)
        }.getOrElse {
            Log.w(TAG, "대화 기록 읽기 실패", it)
            emptyList()
        }
    }

    fun clear() {
        runCatching { file.delete() }
    }

    private fun parse(line: String): Row? {
        if (line.isBlank()) return null
        val parts = line.split('\t')
        if (parts.size < 3) return null
        return Row(parts[0], parts[1], parts.drop(2).joinToString("\t"))
    }

    private fun sanitize(text: String): String =
        text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    private fun trimIfNeeded() {
        if (!file.exists()) return
        val lines = file.readLines(Charsets.UTF_8)
        if (lines.size <= MAX_LINES) return
        file.writeText(lines.takeLast(MAX_LINES).joinToString("\n") + "\n", Charsets.UTF_8)
    }
}
