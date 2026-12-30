package com.helltar.vusan.i18n

import com.helltar.vusan.grouplog.ChatErasure
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.common.escapeHtml
import kotlin.time.Duration

internal object SpanishMessages : Messages {

    override val startReply = "Hola. Solo dime qué necesitas"

    override val busyReply = "Espera, todavía estoy con tu petición anterior"

    override val fallbackErrorReply = "Algo falló, inténtalo otra vez"

    override val overloadedReply = "Ahora mismo hay demasiadas peticiones, dame un momento e inténtalo de nuevo"
    override val signInRequiredReply = "Mi sesión en el servicio de IA caducó, hay que iniciar sesión de nuevo"

    override val contentPolicyReply = "Eso no pasó, plantéalo de otra forma"

    override val answerCutShortNotice = "⚠️ Algo falló antes de terminar, así que esta respuesta puede estar incompleta."

    override val formattingAsFileNotice =
        "Telegram no pudo mostrar el formato, así que aquí va la respuesta completa como archivo"

    override val privateBlockedNotice =
        "Quería escribirte en privado pero no puedo. Abre mi chat, pulsa /start y vuelve a preguntar"

    override val conversationClearedReply =
        "El historial de este chat está borrado. Los demás chats, la memoria y las tareas programadas siguen igual"

    override val turnStoppedNotice = "Paro aquí. Lo que ya envié se queda, el historial y los archivos no cambian"

    override val turnInterruptedNotice = "Me reinicio, así que esto queda a medias. Pídemelo otra vez en un minuto"

    override val nothingToStopReply = "Ahora mismo no hago nada, no hay nada que detener"

    override val turnStopButton = "Detener"

    override val turnStopNotOwnerAlert = "Esta petición es de otra persona."

    override val voiceEmptyReply = "No se oye nada en ese mensaje de voz, inténtalo otra vez o escríbelo"

    override val voiceTranscriptionFailedReply = "No pude entender ese mensaje de voz, mejor escríbelo"
    override val voiceUnsupportedReply = "Aquí no puedo escuchar mensajes de voz, mejor escríbelo"

    override val inlineChoiceNotOwnerAlert = "Esta elección era para otra persona."

    override val inlineChoiceUnavailableAlert = "Esta elección ya no está disponible."

    override val inlineChoiceErrorAlert = "No pude aplicar esa elección — inténtalo otra vez."

    override val taskMenuNotOwnerAlert = "Este menú de tareas es de otra persona."

    override val taskMenuUnavailableAlert = "Esa tarea ya no está disponible."

    override val taskMenuPastOnceAlert = "Esta tarea de una sola vez ya pasó, así que no se puede reanudar."

    override val taskMenuErrorAlert = "No pude actualizar la tarea — inténtalo otra vez."

    override val taskTagCarrier = "Tarea programada"

    override val taskTagGoneAlert = "Esta tarea ya terminó."

    override val taskMenuRefreshButton = "Actualizar"

    override val taskMenuBackButton = "Volver"

    override val taskMenuDeleteButton = "Eliminar"

    override val tasksCommandDescription = "Gestionar tareas programadas"
    override val clearCommandDescription = "Borrar el historial de la conversación"
    override val stopCommandDescription = "Detener lo que estoy haciendo ahora"
    override val sandboxCommandDescription = "Mostrar mi sandbox y mi sitio"

    override val sandboxNoneReply = "Todavía no tienes un sandbox. Aparecerá la primera vez que ejecute o construya algo para ti"

    override val sandboxNotPersonalReply =
        "Un sandbox pertenece a una sola persona, y esto llegó desde una cuenta que usan muchas. Escribe desde la tuya"

    override val sandboxUnavailableReply = "El sandbox no responde ahora mismo. Inténtalo un poco más tarde"

    override val sandboxTitle = "Tu sandbox"

    override val ownViewPrompt = "Aquí no puedo responderte solo a ti, así que pulsa el botón: solo tú verás lo que muestra."

    override val ownTasksButton = "Mis tareas"

    override val ownSandboxButton = "Mi sandbox"

    override val ownViewFailedAlert = "No pude mostrártelo — inténtalo otra vez."

    override val forgetCommandDescription = "Olvidar un grupo"
    override val forgetMenuTitle = "¿Qué grupo olvido?"
    override val forgetMenuEmpty = "No tengo registro de ningún grupo."
    override val forgetLogButton = "Registro y diario"
    override val forgetEverythingButton = "Todo sobre el grupo"
    override val forgetConfirmButton = "Sí, olvidar"
    override val forgetCancelButton = "Cancelar"
    override val forgetCancelledReply = "No se olvidó nada."
    override val forgetUnavailableAlert = "Este menú está desactualizado — envía /forget otra vez."

    override val ephemeralChatReply =
        "Esto solo lo vemos tú y yo, y yo respondo a la vista de todos. Escríbeme un mensaje normal"

    override val taskRecurrenceOnce = "una vez"

    override fun forgetChatSummary(title: String, messages: Long, from: String?, to: String?, diaryDays: Long): String =
        buildString {
            append("«$title»: $messages mensajes")
            if (from != null && to != null) append(", del $from al $to")
            append(", un diario de $diaryDays días.\n\n")
            append("Registro y diario: todos los mensajes, la búsqueda sobre ellos, lo leído de sus archivos y el diario.\n")
            append("Todo: además lo que recuerdo del grupo y la conversación de cada persona conmigo allí.\n\n")
            append("Las tareas programadas se quedan en ambos casos.")
        }

    override fun forgetConfirmation(title: String, everything: Boolean): String =
        if (everything) "¿Olvidar todo sobre «$title»? No se puede deshacer." else "¿Olvidar el registro y el diario de «$title»? No se puede deshacer."

    override fun forgetDone(title: String, erased: ChatErasure.Erased): String =
        buildString {
            append("Olvidé «$title»: ${erased.messages} mensajes y ${erased.diaryEntries} entradas del diario")
            if (erased.memories > 0 || erased.conversationMessages > 0) {
                append(", ${erased.memories} recuerdos y ${erased.conversationMessages} mensajes de conversaciones con ${erased.people} personas")
            }
            append(".\n\n")
            append("Las copias de la base de datos hechas antes aún lo contienen, y lo que ya se envió al modelo se queda con su proveedor.")
        }

    override fun voiceTooLongReply(durationSeconds: Long, maxSeconds: Long): String =
        "Ese mensaje de voz dura ${durationSeconds}s y yo escucho hasta ${maxSeconds}s. Manda uno más corto o escríbelo"

    override fun subscriptionLimitReply(untilReset: Duration?): String =
        untilReset
            ?.let { "Llegué al límite de uso, se renueva en unos ${waitLabel(it)}, inténtalo entonces" }
            ?: "Llegué al límite de uso por ahora, inténtalo más tarde"

    private fun waitLabel(untilReset: Duration): String =
        untilReset.toComponents { days, hours, minutes, _, _ ->
            when {
                days > 0 -> "$days d $hours h"
                hours > 0 -> "$hours h $minutes min"
                minutes > 0 -> "$minutes min"
                else -> "un minuto"
            }
        }

    override fun inlineChoiceSelected(option: String) = "✅ Elegido: $option"

    override fun taskMenuTitle(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "<b>🗓️ Tus tareas programadas en este chat</b>"
        else
            "<b>🗓️ Tus tareas programadas</b>"

    override fun taskMenuCapacity(currentChatOnly: Boolean, listed: Int, total: Int, limit: Int): String =
        if (currentChatOnly)
            "<i>En este chat: $listed\nEn todos los chats: $total · límite: $limit</i>"
        else
            "<i>Tareas: $total · límite: $limit</i>"

    override fun taskMenuEmpty(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "No tienes tareas programadas en este chat."
        else
            "No tienes tareas programadas."

    override fun taskMenuHiddenNotice(hidden: Int) =
        "<i>Otras $hidden no caben aquí — pregúntame por ellas con tus palabras.</i>"

    override fun sandboxState(running: Boolean, commandsRunning: Int): String =
        when {
            !running -> "💤 Detenido, el próximo comando lo inicia"
            commandsRunning > 0 -> "🟢 En marcha · comandos en curso: $commandsRunning"
            else -> "🟢 En marcha"
        }

    override fun sandboxFilesKept(until: String, daysLeft: Long): String =
        "📦 Archivos guardados hasta el $until (días restantes: $daysLeft)"

    override fun sandboxFilesReleased(on: String): String =
        "📦 Los archivos se borraron el $on porque el sandbox no se usaba. El próximo comando empieza con uno vacío"

    override fun sandboxSnapshots(count: Int, limit: Int?): String =
        "📸 Instantáneas: $count" + limit?.let { " de $it" }.orEmpty()

    override fun sandboxSite(url: String, files: Int, size: String, until: String, daysLeft: Long): String =
        "🌐 Sitio: $url\n↳ Archivos: $files · $size · en línea hasta el $until (días restantes: $daysLeft)"

    override fun taskRecurrenceEvery(interval: String) = "cada $interval"

    override fun taskRecurrenceCron(expression: String) = "cron · $expression"

    override fun taskMenuItem(
        id: Long,
        label: String,
        nextFire: String,
        recurrence: String,
        paused: Boolean,
        deliversElsewhere: TaskDeliveryElsewhere?,
        onlyOnNews: Boolean,
    ): String =
        buildString {
            append("<b>#$id · $label</b>\n")
            append("🕒 $nextFire\n")
            append("🔁 $recurrence\n")
            if (onlyOnNews) append("🔎 Escribe solo cuando hay novedades\n")

            when (deliversElsewhere) {
                TaskDeliveryElsewhere.PRIVATE_CHAT -> append("✉️ Por privado\n")
                TaskDeliveryElsewhere.GROUP -> append("👥 A su grupo\n")
                null -> Unit
            }

            append(if (paused) "⏸️ En pausa" else "🟢 Activa")
        }

    override fun taskMenuPauseButton(id: Long) = "Pausar #$id"

    override fun taskMenuResumeButton(id: Long) = "Reanudar #$id"

    override fun taskMenuCancelButton(id: Long) = "Cancelar #$id"

    override fun taskMenuDeleteConfirmation(id: Long, label: String): String =
        "<b>¿Eliminar la tarea #$id · $label?</b>\n\nEsto no se puede deshacer."

    override fun taskMissedNotice(id: Long, title: String?, scheduledFor: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Me salté la tarea #$id$label programada para $scheduledFor: no estaba disponible."
    }

    override fun taskFailedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ La tarea #$id$label no llegó a nada: no pude terminarla."
    }

    override fun taskCheckFailedNotice(id: Long, title: String?, since: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ La tarea #$id$label no funciona: su comprobación falla desde $since."
    }

    override fun taskPausedAfterFailuresNotice(id: Long, title: String?, times: Int): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ La tarea #$id$label está en pausa tras $times fallos seguidos. Si algo en ella está mal, cámbiala; puedes reanudarla en /tasks."
    }

    override fun taskSandboxAwayNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Me salté la tarea #$id$label: el sandbox no está disponible. Lo intentaré de nuevo según lo programado."
    }

    override fun taskPrivateChatClosedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ La tarea #$id$label está en pausa: no puedo escribir a su dueño por privado. Abre mi chat, pulsa /start y reanúdala en /tasks."
    }

    override fun taskOwnerLeftNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ La tarea #$id$label está en pausa porque ya no estás en el grupo donde se programó. Si vuelves, reanúdala en /tasks."
    }

    override fun taskGroupAccessLostNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ La tarea #$id$label está en pausa porque ya no puedo escribir en el grupo donde se programó."
    }

    override fun taskTagAlert(id: Long, owner: String, recurrence: String, nextFire: String?) =
        "⏰ Tarea #$id · $owner\nRepetición: $recurrence\n" + (nextFire?.let { "Próxima: $it" } ?: "En pausa")

    override fun fallbackModelNote(model: String, primaryBackIn: Duration?): String =
        "↳ en el modelo de reserva: <code>${model.escapeHtml()}</code>" +
                primaryBackIn?.let { "\n↳ el habitual vuelve en unos <b>${waitLabel(it)}</b>" }.orEmpty()

    override fun progressDone(elapsed: Duration): String =
        elapsed.toComponents { minutes, seconds, _ ->
            if (minutes > 0) "Listo en $minutes min $seconds s" else "Listo en ${maxOf(seconds, 1)} s"
        }

    override fun progressLabel(activity: ToolActivity): String =

        when (activity) {
            ToolActivity.WRITING -> "Escribiendo la respuesta"
            ToolActivity.SEARCHING_WEB -> "Buscando en la web"
            ToolActivity.READING_PAGE -> "Leyendo la página"
            ToolActivity.READING_CHANNEL -> "Leyendo el canal"
            ToolActivity.READING_TRANSCRIPT -> "Leyendo la transcripción del vídeo"
            ToolActivity.READING_CHAT_LOG -> "Leyendo el historial del chat"
            ToolActivity.SEARCHING_IMAGES -> "Buscando imágenes"
            ToolActivity.SEARCHING_GIF -> "Buscando un GIF"
            ToolActivity.DRAWING -> "Dibujando"
            ToolActivity.FILMING -> "Filmando"
            ToolActivity.RUNNING_CODE -> "Ejecutando código"
            ToolActivity.LOOKING_AT_IMAGE -> "Mirando la imagen"
            ToolActivity.WATCHING_VIDEO -> "Viendo el vídeo"
            ToolActivity.DOWNLOADING_VIDEO -> "Descargando el vídeo"
            ToolActivity.DOWNLOADING_AUDIO -> "Sacando el audio"
            ToolActivity.SENDING_FILE -> "Preparando el archivo"
            ToolActivity.SPEAKING -> "Grabando un mensaje de voz"
            ToolActivity.REMEMBERING -> "Actualizando lo que recuerdo"
            ToolActivity.MANAGING_TASKS -> "Actualizando tus tareas programadas"
        }
}
