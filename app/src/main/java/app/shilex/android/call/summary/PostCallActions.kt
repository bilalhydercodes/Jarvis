package app.shilex.android.call.summary

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import app.shilex.android.reminders.Reminders
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Post-call actions launched from Call Summaries.
 * Preserves all existing JARVIS safety/confirmation rules: every external communication or
 * calendar/contact edit opens the target app pre-filled so the user taps Call/Send/Save.
 */
object PostCallActions {
    fun openDialer(context: Context, number: String): Boolean {
        val clean = number.trim()
        if (clean.isEmpty()) return false
        val intent = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", clean, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun draftSms(context: Context, number: String, summary: CallSummary): Boolean {
        val clean = number.trim()
        if (clean.isEmpty()) return false
        val body = "Hi${summary.callerName.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}, following up on your call regarding: ${summary.reason.take(80)}"
        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", clean, null))
            .putExtra("sms_body", body)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun draftWhatsApp(context: Context, number: String, summary: CallSummary): Boolean {
        val digits = number.filter(Char::isDigit)
        if (digits.length < 8) return false
        val withCountry = if (digits.length == 10) "91$digits" else digits
        val body = "Hi${summary.callerName.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}, following up on your call (${summary.reason.take(80)})."
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=$withCountry&text=${Uri.encode(body)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun createReminder(context: Context, summary: CallSummary, minutesFromNow: Long = 30): String {
        val who = summary.callerName.ifBlank { summary.callerNumber.ifBlank { "Caller" } }
        val at = LocalDateTime.now().plusMinutes(minutesFromNow)
        Reminders(context).add("Call back $who: ${summary.reason.take(80)}", at)
        return "Reminder set for $minutesFromNow minutes from now."
    }

    fun addCalendarEvent(context: Context, summary: CallSummary): Boolean {
        val who = summary.callerName.ifBlank { summary.callerNumber.ifBlank { "Caller" } }
        val startMs = LocalDateTime.now().plusHours(1).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, "Follow up: $who")
            .putExtra(CalendarContract.Events.DESCRIPTION, summary.conciseSummary)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, startMs + 30 * 60_000L)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun saveContact(context: Context, summary: CallSummary): Boolean {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            if (summary.callerName.isNotBlank()) putExtra(ContactsContract.Intents.Insert.NAME, summary.callerName)
            if (summary.callerNumber.isNotBlank()) putExtra(ContactsContract.Intents.Insert.PHONE, summary.callerNumber)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}
