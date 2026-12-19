package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.fossify.commons.extensions.getMyContactsCursor
import org.fossify.commons.helpers.SimpleContactsHelper
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.PhoneNumber
import org.fossify.commons.models.SimpleContact
import org.fossify.messages.extensions.checkAndDeleteOldMessages
import org.fossify.messages.extensions.getConversations
import org.fossify.messages.extensions.getNameFromAddress
import org.fossify.messages.extensions.getNotificationBitmap
import org.fossify.messages.extensions.getThreadId
import org.fossify.messages.extensions.insertNewSMS
import org.fossify.messages.extensions.insertOrUpdateConversation
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.extensions.shouldUnarchive
import org.fossify.messages.extensions.showReceivedMessageNotification
import org.fossify.messages.extensions.spamMessagesDB
import org.fossify.messages.extensions.updateConversationArchivedStatus
import org.fossify.messages.helpers.CallLogNotes
import org.fossify.messages.helpers.SpamFilter
import org.fossify.messages.helpers.TelegramAvatars
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.models.Message
import org.fossify.messages.models.SpamMessage

class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appContext = context.applicationContext

        ensureBackgroundThread {
            try {
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                if (parts.isEmpty()) return@ensureBackgroundThread

                // this is how it has always worked, but need to revisit this.
                val address = parts.last().originatingAddress.orEmpty()
                if (address.isBlank()) return@ensureBackgroundThread
                val subject = parts.last().pseudoSubject.orEmpty()
                val status = parts.last().status
                val body = buildString { parts.forEach { append(it.messageBody.orEmpty()) } }

                val date = System.currentTimeMillis()
                val dateSent = parts.first().timestampMillis // sms-man: real send time, shown in Properties
                val subscriptionId = intent.getIntExtra("subscription", -1)

                // sms-man: blocked numbers / keywords and spam go only to the app's own spam folder (no system DB
                // row, no thread, no notification), instead of being dropped. See SpamFilter.decide for the rules.
                // This runs before getThreadId(), which would create an empty thread in the system DB.
                val decision = SpamFilter.decide(appContext, address, body)
                if (decision is SpamFilter.Decision.Spam &&
                    saveSpam(appContext, address, body, date, subscriptionId, decision)
                ) {
                    return@ensureBackgroundThread
                }

                // sms-man: getOrCreateThreadId can fail for a moment (returns 0): try again
                var threadId = appContext.getThreadId(address)
                var tries = 1
                while (threadId <= 0L && tries < 3) {
                    Thread.sleep(300)
                    threadId = appContext.getThreadId(address)
                    tries++
                }

                handleMessageSync(
                    context = appContext,
                    address = address,
                    subject = subject,
                    body = body,
                    date = date,
                    dateSent = dateSent,
                    threadId = threadId,
                    subscriptionId = subscriptionId,
                    status = status
                )
                appContext.checkAndDeleteOldMessages() // sms-man: daily "delete old messages"
            } finally {
                pending.finish()
            }
        }
    }

    /** Save the SMS in the spam folder. false = it could not be saved (then it goes to the inbox). */
    private fun saveSpam(
        context: Context,
        address: String,
        body: String,
        date: Long,
        subscriptionId: Int,
        decision: SpamFilter.Decision.Spam
    ): Boolean {
        return try {
            context.spamMessagesDB.insert(
                SpamMessage(
                    address = address,
                    body = body,
                    date = date,
                    subscriptionId = subscriptionId,
                    reason = decision.reason,
                    percent = decision.percent
                )
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun handleMessageSync(
        context: Context,
        address: String,
        subject: String,
        body: String,
        date: Long,
        dateSent: Long,
        read: Int = 0,
        threadId: Long,
        type: Int = Telephony.Sms.MESSAGE_TYPE_INBOX,
        subscriptionId: Int,
        status: Int
    ) {
        val photoUri = SimpleContactsHelper(context).getPhotoUriFromPhoneNumber(address)
        // sms-man: a number without a contact photo can have a downloaded Telegram picture and a call log note
        CallLogNotes.ensureLoaded(context)
        val isContact = SimpleContactsHelper(context).getNameFromPhoneNumber(address) != address
        val avatarPath = photoUri.ifEmpty {
            TelegramAvatars.getCachedFile(context, address, isContact)?.absolutePath.orEmpty()
        }
        val bitmap = context.getNotificationBitmap(avatarPath)
        if (photoUri.isEmpty()) TelegramAvatars.fetchInBackground(context, address, isContact)

        // sms-man: if the system database refuses the insert, try again. The message must be in the system
        // database first; the app's own cache only follows it (a cache-only "ghost" message disappears later).
        var newMessageId = 0L
        for (attempt in 1..3) {
            newMessageId = context.insertNewSMS(
                address = address,
                subject = subject,
                body = body,
                date = date,
                read = read,
                threadId = threadId,
                type = type,
                subscriptionId = subscriptionId,
                dateSent = dateSent
            )
            if (newMessageId > 0L) break
            Thread.sleep(300)
        }
        val savedInSystemDb = newMessageId > 0L

        if (savedInSystemDb) {
            context.getConversations(threadId).firstOrNull()?.let { conv ->
                runCatching { context.insertOrUpdateConversation(conv) }
            }
        }

        val senderName = context.getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true).use {
            context.getNameFromAddress(address, it)
        }

        val participant = SimpleContact(
            rawId = 0,
            contactId = 0,
            name = senderName,
            photoUri = photoUri,
            phoneNumbers = arrayListOf(PhoneNumber(value = address, type = 0, label = "", normalizedNumber = address)),
            birthdays = ArrayList(),
            anniversaries = ArrayList()
        )

        val message = Message(
            id = newMessageId,
            body = body,
            type = type,
            status = status,
            participants = arrayListOf(participant),
            date = (date / 1000).toInt(),
            read = false,
            threadId = threadId,
            isMMS = false,
            attachment = null,
            senderPhoneNumber = address,
            senderName = senderName,
            senderPhotoUri = photoUri,
            subscriptionId = subscriptionId
        )

        if (savedInSystemDb) {
            context.messagesDB.insertOrUpdate(message)
        }

        if (savedInSystemDb && context.shouldUnarchive()) {
            context.updateConversationArchivedStatus(threadId, false)
        }

        refreshMessages()
        refreshConversations()
        context.showReceivedMessageNotification(
            messageId = newMessageId,
            isMms = false,
            address = address,
            senderName = senderName,
            body = body,
            threadId = threadId,
            bitmap = bitmap
        )
    }
}
