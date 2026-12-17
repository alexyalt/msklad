package ru.msklad.scanner.data

import android.content.Context
import java.io.File

/** Журнал операций приложения в `filesDir`: один файл на всё, чистится по глубине 3 суток. */
fun operationLog(context: Context): OperationLog =
    OperationLog(File(context.applicationContext.filesDir, OperationLog.FILE_NAME))
