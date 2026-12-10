package com.basepos.pos.common.utils

import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.text.take
import kotlin.text.toInt

object TimeUtil {
    fun parseField7ToDateTime(field7: String): String {
        return try {
            val outputFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            val inputFormat = SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault())

            val calendar = Calendar.getInstance()
            val currentYear = calendar.get(Calendar.YEAR)
            val currentMonth = calendar.get(Calendar.MONTH) + 1

            val transactionMonth = field7.take(2).toInt()

            val year = if (currentMonth == 1 && transactionMonth == 12) {
                currentYear - 1
            } else {
                currentYear
            }

            val date = inputFormat.parse("$year$field7")
            outputFormat.format(date)
        } catch (e: Exception) {
            Timber.e(e)
            ""
        }
    }
}