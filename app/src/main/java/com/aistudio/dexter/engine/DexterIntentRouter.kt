package com.aistudio.dexter.engine

import com.aistudio.dexter.data.model.Priority
import java.util.regex.Pattern

data class ParsedIntent(
    val intent: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val confidence: Float = 0.99f,
    val requiresConfirmation: Boolean = false,
    val confirmationPrompt: String? = null,
    val isNegationOrClarification: Boolean = false
)

data class FinancialMatch(
    val amountRupees: Double,
    val amountMinor: Long,
    val description: String,
    val category: String,
    val type: String = "DEBIT" // DEBIT or CREDIT
)

data class JournalMatch(
    val content: String,
    val title: String,
    val mood: String,
    val category: String
)

data class ProjectVoiceMatch(
    val name: String,
    val deadline: String = "",
    val milestones: List<String> = emptyList()
)

data class ParsedGoal(
    val title: String,
    val category: String = "Personal",
    val targetAmount: Double = 0.0,
    val metricUnit: String = "₹",
    val targetDate: String = ""
)

data class ScheduleBlockMatch(
    val title: String,
    val startTime: String,
    val endTime: String,
    val category: String = "Deep Work"
)

data class PersonMatch(
    val name: String,
    val relationType: String = "Friend",
    val phone: String = ""
)

data class HydrationMatch(
    val amountMl: Int
)

data class SleepMatch(
    val bedtime: String,
    val waketime: String,
    val durationText: String,
    val qualityRating: Int = 4,
    val qualityLabel: String = "Restful"
)

data class MoodMatch(
    val mood: String,
    val energyLevel: String = "Medium",
    val note: String = ""
)

data class HabitMatch(
    val name: String,
    val frequency: String = "Daily",
    val reminderTime: String = "08:00 AM",
    val category: String = "Health"
)

data class KnowledgeMatch(
    val title: String,
    val content: String,
    val category: String = "Personal Profile",
    val isCoreMemory: Boolean = false
)

data class CaptureMatch(
    val noteText: String,
    val categoryTag: String = "General"
)

data class RuleMatch(
    val ruleText: String,
    val enforcementLevel: String = "Strict"
)

object DexterIntentRouter {

    fun stripWakeWord(input: String): String {
        val pattern = Pattern.compile("^\\s*(?:hey\\s+|ok\\s+|okay\\s+|hi\\s+|hello\\s+)?(?:dexter|alexa|buddy)[,\\s:]*\\s*", Pattern.CASE_INSENSITIVE)
        return pattern.matcher(input).replaceFirst("").trim()
    }

    private val NUMBER_WORD_MAP = mapOf(
        "zero" to 0L, "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L,
        "five" to 5L, "six" to 6L, "seven" to 7L, "eight" to 8L, "nine" to 9L,
        "ten" to 10L, "eleven" to 11L, "twelve" to 12L, "thirteen" to 13L, "fourteen" to 14L,
        "fifteen" to 15L, "sixteen" to 16L, "seventeen" to 17L, "eighteen" to 18L, "nineteen" to 19L,
        "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L,
        "sixty" to 60L, "seventy" to 70L, "eighty" to 80L, "ninety" to 90L
    )

    private val SCALE_WORD_MAP = mapOf(
        "hundred" to 100L, "thousand" to 1000L, "lakh" to 100000L, "lakhs" to 100000L
    )

    /**
     * Converts spoken English number phrases ("fifty", "twenty five", "two hundred", "one thousand five hundred")
     * into digits while preserving surrounding command wording intact.
     */
    fun replaceSpokenNumbers(input: String): String {
        val singleNum = "(?:zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)"
        val scaleNum = "(?:hundred|thousand|lakhs?)"
        val numberPhraseRegex = Pattern.compile(
            "\\b(?:(?:$singleNum(?:[\\s-]+$singleNum)*)(?:[\\s-]+$scaleNum(?:[\\s-]+(?:and[\\s-]+)?(?:$singleNum(?:[\\s-]+$singleNum)*)(?:[\\s-]+$scaleNum)*)?)*|$scaleNum(?:[\\s-]+(?:and[\\s-]+)?$singleNum(?:[\\s-]+$singleNum)*)?)\\b",
            Pattern.CASE_INSENSITIVE
        )
        val matcher = numberPhraseRegex.matcher(input)
        val sb = StringBuffer()
        while (matcher.find()) {
            val phrase = matcher.group()
            val value = parseSpokenNumberPhrase(phrase)
            if (value != null) {
                matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(value.toString()))
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun parseSpokenNumberPhrase(phrase: String): Long? {
        val words = phrase.lowercase().split(Regex("[\\s-]+")).filter { it.isNotBlank() && it != "and" }
        if (words.isEmpty()) return null
        // Avoid replacing standalone scale words like "hundred" with 0 unless preceded/paired or valid
        var total = 0L
        var current = 0L
        var matchedAny = false
        for (w in words) {
            val unit = NUMBER_WORD_MAP[w]
            if (unit != null) {
                current += unit
                matchedAny = true
            } else {
                val scale = SCALE_WORD_MAP[w] ?: return null
                if (scale == 100L) {
                    current = (if (current == 0L) 1L else current) * 100L
                } else {
                    total += (if (current == 0L) 1L else current) * scale
                    current = 0L
                }
                matchedAny = true
            }
        }
        return if (matchedAny) total + current else null
    }

    /**
     * Pre-normalization pass for raw STT transcripts:
     * 1. Strips wake words ("Hey Dexter", "Alexa", "buddy")
     * 2. Strips polite conversational filler prefixes ("please", "can you", "could you", "i want to")
     * 3. Normalizes spoken number words ("fifty" -> "50", "two hundred" -> "200")
     */
    fun normalizeSpokenText(rawInput: String): String {
        var text = stripWakeWord(rawInput).trim()
        if (text.isBlank()) return ""
        text = text.replace(
            Regex("^(?:please|can you please|can you|could you please|could you|would you please|would you|kindly|i want to|i'd like to|i would like to|help me to|help me)\\s+", RegexOption.IGNORE_CASE),
            ""
        ).trim()
        text = replaceSpokenNumbers(text)
        return text.replace(Regex("\\s+"), " ").trim()
    }

    fun splitCompoundCommand(text: String): List<String> {
        val explicitAndBoundary = Pattern.compile(
            "\\s+and\\s+(?=(?:then\\s+|also\\s+)?(?:remind me|add(?: a)?(?: new)? task|create(?: a)?(?: new)? task|log(?: an?)?|spent|paid|set(?: an?)? alarm|schedule|capture|remember that)\\b)",
            Pattern.CASE_INSENSITIVE
        )
        val explicitParts = explicitAndBoundary.split(text).map { it.trim() }.filter { it.isNotBlank() }
        if (explicitParts.size >= 2) {
            return explicitParts
        }
        val connectors = listOf(
            " and then ", " and also ", " then ",
            "而且", "然后", "并且", "还要",
            " 和 ", " 而且 ", " и ", " затем ", " aur "
        )
        for (connector in connectors) {
            if (text.contains(connector, ignoreCase = true)) {
                val parts = text.split(Regex("(?i)" + Pattern.quote(connector)))
                val trimmedParts = parts.map { it.trim() }.filter { it.isNotBlank() }
                if (trimmedParts.size >= 2) {
                    return trimmedParts
                }
            }
        }
        return emptyList()
    }

    fun parse(rawInput: String): ParsedIntent {
        val text = normalizeSpokenText(rawInput)
        if (text.isBlank()) {
            return ParsedIntent("EMPTY", isNegationOrClarification = true)
        }

        val lower = text.lowercase().trim()

        // -1. Hands-Free 5-Second Voice Undo (uniform across Router, Harness2, ViewModel & VoiceLab)
        if (lower == "undo" || lower == "undo that" || lower == "undo last action" || lower == "revert last action") {
            return ParsedIntent("UNDO_LAST_ACTION")
        }

        // 0. Chained Multi-Command Detection (e.g. "add task review code and spent 35 on coffee")
        val chainedParts = splitCompoundCommand(text)
        if (chainedParts.size >= 2) {
            val subIntents = chainedParts.map { parse(it) }
            val areAllActionable = subIntents.all {
                it.intent != "UNKNOWN" && it.intent != "EMPTY" && it.intent != "NEGATION_SAFETY" && !it.isNegationOrClarification
            }
            if (areAllActionable) {
                return ParsedIntent(
                    intent = "CHAINED_MULTI_COMMAND",
                    parameters = mapOf("subIntents" to subIntents),
                    confidence = 0.93f
                )
            }
        }

        // 1. Proactive Alarm & Morning Wake-Up Conversational Interaction (Handles "Alexa stop alarm", "I'm awake", "Snooze")
        if (lower.matches(Regex("^(?:yes\\s+)?(?:i'm|i am|i got|i have)?\\s*(?:awake|up|risen|ready)(?:\\s+now)?$")) ||
            lower == "i'm awake" || lower == "i am awake" || lower == "i'm up" || lower == "i am up" ||
            lower == "good morning" || lower == "yes i am" || lower == "yes i'm awake" || lower == "i am awake now" ||
            lower == "i got up" || lower == "i'm awake now") {
            return ParsedIntent("ALARM_I_AM_AWAKE")
        }

        if (lower.contains("snooze") || lower.contains("5 more minutes") || lower.contains("five more minutes") ||
            lower.contains("10 more minutes") || lower.contains("ten more minutes") ||
            lower.contains("give me 5 minutes") || lower.contains("let me sleep") || lower == "sleep more") {
            val minutes = if (lower.contains("10") || lower.contains("ten")) 10 else 5
            return ParsedIntent("ALARM_SNOOZE", parameters = mapOf("minutes" to minutes))
        }

        if (lower.matches(Regex("^(?:stop|dismiss|turn off|cancel|shut off|shut up|kill)\\s+(?:the\\s+)?(?:alarm|reminder|timer|ringing)?$")) ||
            lower == "stop alarm" || lower == "dismiss alarm" || lower == "turn off alarm" ||
            lower == "stop the alarm" || lower == "cancel alarm" || lower == "dismiss") {
            return ParsedIntent("ALARM_DISMISS")
        }

        // 2. Negation Safety Check
        if (isNegation(lower)) {
            return ParsedIntent(
                intent = "NEGATION_SAFETY",
                isNegationOrClarification = true
            )
        }

        // 2.05 System / Diagnostic / Live Device Resource Status Check (RAM & Battery)
        if (!lower.matches(Regex("^(?:create|add|delete|remove|cancel|complete)\\s+(?:a\\s+)?(?:task|goal|project|habit|note|rule|alarm)\\b.*")) &&
            (lower.contains(
                Regex("\\b(?:system\\s+update|system\\s+diagnostic|diagnostic\\s+update|system\\s+status|diagnostic\\s+status|system\\s+health|device\\s+status|memory\\s+usage|memory\\s+status|how\\s+much\\s+ram|ram\\s+usage|ram\\s+consumed|battery\\s+percentage|battery\\s+consume|battery\\s+level|battery\\s+status|ram\\s+and\\s+battery|battery\\s+and\\s+ram)\\b")
            ) || (lower.contains(Regex("\\bram\\b")) && lower.contains(Regex("\\b(?:usage|consume|consumed|consuming|used|free|memory|battery|device|system|app|this)\\b"))))
        ) {
            return ParsedIntent("SYSTEM_DIAGNOSTIC_STATUS")
        }

        // 2.06 Durable Personal Fact Learning ("remember that I...", "my work shift is...", "my preference is...")
        val coreFactMatch = extractKnowledgeVault(text)
        if (coreFactMatch != null && coreFactMatch.isCoreMemory) {
            return ParsedIntent(
                intent = "SAVE_KNOWLEDGE",
                parameters = mapOf(
                    "title" to coreFactMatch.title,
                    "content" to coreFactMatch.content,
                    "category" to coreFactMatch.category,
                    "is_core_memory" to true
                )
            )
        }

        // 2a. Generic 16-Segment COUNT queries ("how many tasks are pending", "count my goals", etc.)
        val matrixCount = extractMatrixCount(text, lower)
        if (matrixCount != null) {
            return matrixCount
        }

        // 2b. Interrogative Voice Query Guard (Android STT never includes '?')
        val queryIntent = interrogativeQueryGuard(lower, text)
        if (queryIntent != null) {
            return queryIntent
        }

        // 3. Daily Briefing & Evening Summary
        if (lower.contains("evening summary") || lower.contains("end of day summary") || lower.contains("evening briefing") ||
            lower.contains("wrap up the day") || lower.contains("close out today")) {
            return ParsedIntent("EVENING_SUMMARY")
        }

        if (lower.contains("briefing") || lower.contains("morning summary") || lower == "daily summary" ||
            lower.contains("start briefing") || lower.contains("read briefing") || lower.contains("read my briefing") ||
            lower.contains("what does my day look like") || lower.contains("what is my day like")) {
            return ParsedIntent("DAILY_BRIEFING")
        }

        // 3b. Explicit Task Creation Precedence:
        // Commands starting explicitly with "create a [high priority] task...", "add task..." win over incidental nouns ("book", "reading", "call") in other segments.
        if (lower.matches(Regex("^(?:create|add|ad|crate|new|make)\\s+(?:a\\s+|an\\s+|new\\s+)?(?:(?:high|urgent|critical|low|normal|important)\\s+(?:priority\\s+)?)?(?:task|to-?do|todo)\\b.*")) &&
            !(lower.startsWith("make ") && extractMatrixUpdate(text, lower) != null)
        ) {
            val explicitTask = extractTaskCreation(text)
            if (explicitTask != null) {
                return ParsedIntent(
                    intent = "CREATE_TASK",
                    parameters = mapOf("title" to explicitTask.first, "priority" to explicitTask.second)
                )
            }
        }

        // 4. Complete All Tasks
        if (lower.contains("complete all") || lower.contains("finish all") || lower.contains("complete everything") ||
            Regex("\\b(?:mark|set|complete|finish)\\s+all\\s+(?:pending\\s+|my\\s+|the\\s+)?tasks\\s*(?:complete|completed|done|finished)?\\b").containsMatchIn(lower)
        ) {
            return ParsedIntent(
                intent = "COMPLETE_ALL_TASKS",
                requiresConfirmation = true,
                confirmationPrompt = "Mark all pending tasks complete. Confirm?"
            )
        }

        // 5. Complete Task (By ID, Title, or Contextual Active Task)
        val completeIdMatch = Pattern.compile("^(?:complete|finish|mark)\\s+(?:task\\s+)?#?(\\d+)(?:\\s+done|\\s+as\\s+done)?$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (completeIdMatch.find()) {
            val id = completeIdMatch.group(1)?.toLongOrNull() ?: 0L
            return ParsedIntent(
                intent = "COMPLETE_TASK",
                parameters = mapOf("taskId" to id),
                requiresConfirmation = false
            )
        }

        // Active task pronouns: "complete this task", "mark this task complete", "mark task done", "finish this task", "complete this", "complete task"
        val completeActiveMatch = Pattern.compile("^(?:mark|finish|complete)\\s+(?:this|the|current)?\\s*(?:task)?\\s*(?:as\\s+)?(?:done|complete|completed|finished)?$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (completeActiveMatch.find() && (lower.contains("task") || lower.contains("this") || lower.contains("done") || lower.contains("complete") || lower.contains("finish"))) {
            return ParsedIntent(
                intent = "COMPLETE_TASK_TITLE",
                parameters = mapOf("title" to "this"),
                requiresConfirmation = false
            )
        }

        // 5b. Generic 16-Segment UPDATE / EDIT BEFORE COMPLETE_TASK_TITLE so non-task updates
        // ("mark goal X completed", "mark alert Y completed") and task status resets ("mark reading book pending") never collide.
        val matrixUpdate = extractMatrixUpdate(text, lower)
        if (matrixUpdate != null) {
            return matrixUpdate
        }

        val nonTaskTargetGuard = Regex(
            "\\b(milestone|milestones|project|projects|habit|habits|goal|goals|alert|alerts|attention|intake|capture|alarm|alarms|reminder|reminders|rule|rules|sleep|hydration|mood|note|notes|journal|diary|vault|knowledge|contact|person|pending|open)\\b",
            RegexOption.IGNORE_CASE
        )

        val completeTitleMatch = Pattern.compile("^(?:mark|finish|complete)\\s+(?:task\\s+)?['\"]?([^'\"]+?)['\"]?(?:\\s+(?:done|complete|as\\s+done|completed))?$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (completeTitleMatch.find()) {
            val title = completeTitleMatch.group(1)?.trim() ?: ""
            if (title.isNotEmpty() && !title.equals("all", ignoreCase = true) && !nonTaskTargetGuard.containsMatchIn(lower) && !title.equals("this", ignoreCase = true) && !title.equals("this task", ignoreCase = true)) {
                return ParsedIntent(
                    intent = "COMPLETE_TASK_TITLE",
                    parameters = mapOf("title" to title),
                    requiresConfirmation = false
                )
            }
        }

        // 5c. Non-Task 16-Segment DELETE ("delete goal ...", "delete alarm ...", "remove habit ...")
        val matrixDelete = extractMatrixDelete(text, lower)
        if (matrixDelete != null) {
            return matrixDelete
        }

        // 6. Cancel Task
        val cancelIdMatch = Pattern.compile("^(?:cancel|delete|remove|abandon)\\s+(?:task\\s+)?#?(\\d+)$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (cancelIdMatch.find()) {
            val id = cancelIdMatch.group(1)?.toLongOrNull() ?: 0L
            return ParsedIntent(
                intent = "CANCEL_TASK",
                parameters = mapOf("taskId" to id),
                requiresConfirmation = false
            )
        }

        // Active task cancel pronouns: "delete this task", "delete task", "cancel this task", "cancel task", "remove this task", "remove task"
        val cancelActiveMatch = Pattern.compile("^(?:cancel|delete|remove|abandon)\\s+(?:this|the|current)?\\s*(?:task)?$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (cancelActiveMatch.find() && (lower.contains("task") || lower.contains("this") || lower.startsWith("delete") || lower.startsWith("cancel") || lower.startsWith("remove"))) {
            return ParsedIntent(
                intent = "CANCEL_TASK_TITLE",
                parameters = mapOf("title" to "this"),
                requiresConfirmation = false
            )
        }

        val cancelTitleMatch = Pattern.compile("(?:cancel|delete|remove)\\s+(?:task\\s+)?['\"]?([^'\"]+?)['\"]?$", Pattern.CASE_INSENSITIVE).matcher(text)
        if (cancelTitleMatch.find() && (lower.startsWith("cancel ") || lower.startsWith("delete ") || lower.startsWith("remove "))) {
            val candidate = cancelTitleMatch.group(1)?.trim() ?: ""
            if (candidate.isNotEmpty() && !candidate.contains("alarm") && !candidate.contains("reminder") && !candidate.equals("this", ignoreCase = true) && !candidate.equals("task", ignoreCase = true)) {
                return ParsedIntent(
                    intent = "CANCEL_TASK_TITLE",
                    parameters = mapOf("title" to candidate),
                    requiresConfirmation = false
                )
            }
        }

        // 7. Alarms & Reminders (Supports time-first: "remind me at 5 PM regarding a team meeting")
        val reminderMatch = extractReminder(text)
        if (reminderMatch != null) {
            val (label, epochMs) = reminderMatch
            return ParsedIntent(
                intent = "CREATE_ALARM",
                parameters = mapOf(
                    "label" to label,
                    "alarmTime" to epochMs,
                    "alarm_time" to epochMs
                ),
                requiresConfirmation = false
            )
        }

        if (lower.contains("cancel alarms") || lower.contains("cancel all reminders") || lower.contains("turn off my alarms") || lower.contains("turn off alarms") ||
            Regex("\\b(?:cancel|delete|clear|remove|turn off)\\s+all\\s+(?:my\\s+|active\\s+|the\\s+)?(?:alarms|reminders)\\b").containsMatchIn(lower)
        ) {
            return ParsedIntent(
                intent = "CANCEL_ALARMS",
                requiresConfirmation = true,
                confirmationPrompt = "Cancel all active alarms. Confirm?"
            )
        }

        // 8. Finance / Expense & Income Logging
        val financeMatch = extractFinance(text)
        if (financeMatch != null) {
            return ParsedIntent(
                intent = if (financeMatch.type == "CREDIT") "LOG_TRANSACTION" else "LOG_EXPENSE",
                parameters = mapOf(
                    "amountMinor" to financeMatch.amountMinor,
                    "amountRupees" to financeMatch.amountRupees,
                    "amount" to financeMatch.amountRupees,
                    "description" to financeMatch.description,
                    "category" to financeMatch.category,
                    "type" to financeMatch.type,
                    "payment_mode" to "UPI"
                )
            )
        }

        // 9. Journal / Note Logging
        val journalMatch = extractJournalNote(text)
        if (journalMatch != null) {
            return ParsedIntent(
                intent = "LOG_JOURNAL",
                parameters = mapOf(
                    "content" to journalMatch.content,
                    "title" to journalMatch.title,
                    "mood" to journalMatch.mood,
                    "category" to journalMatch.category
                )
            )
        }

        // 10. Goals
        val goalMatch = extractGoal(text)
        if (goalMatch != null) {
            return ParsedIntent(
                intent = "CREATE_GOAL",
                parameters = mapOf(
                    "name" to goalMatch.title,
                    "title" to goalMatch.title,
                    "category" to goalMatch.category,
                    "target_amount" to goalMatch.targetAmount,
                    "metric_unit" to goalMatch.metricUnit,
                    "target_date" to goalMatch.targetDate
                )
            )
        }

        // 11a. Complete Milestone: e.g. "complete milestone UI in project Website"
        val completeMilestoneMatch = extractCompleteMilestone(text)
        if (completeMilestoneMatch != null) {
            return ParsedIntent(
                intent = "COMPLETE_MILESTONE",
                parameters = mapOf(
                    "milestone" to completeMilestoneMatch.first,
                    "milestone_name" to completeMilestoneMatch.first,
                    "project_name" to completeMilestoneMatch.second
                )
            )
        }

        // 11b. Add Milestone: e.g. "add milestone Wireframes to project Website"
        val addMilestoneMatch = extractAddMilestone(text)
        if (addMilestoneMatch != null) {
            return ParsedIntent(
                intent = "CREATE_MILESTONE",
                parameters = mapOf(
                    "milestone" to addMilestoneMatch.first,
                    "title" to addMilestoneMatch.first,
                    "project_name" to addMilestoneMatch.second
                )
            )
        }

        // 11c. Update Project Deadline: e.g. "set deadline for project Website to Dec 15"
        val updateDeadlineMatch = extractProjectDeadlineUpdate(text)
        if (updateDeadlineMatch != null) {
            return ParsedIntent(
                intent = "UPDATE_PROJECT_DEADLINE",
                parameters = mapOf("project_name" to updateDeadlineMatch.first, "deadline" to updateDeadlineMatch.second)
            )
        }

        // 11d. Projects & Milestones Creation
        val projectMatch = extractProject(text)
        if (projectMatch != null) {
            val params = mutableMapOf<String, Any?>(
                "name" to projectMatch.name,
                "title" to projectMatch.name
            )
            if (projectMatch.deadline.isNotBlank()) params["deadline"] = projectMatch.deadline
            if (projectMatch.milestones.isNotEmpty()) params["milestones"] = projectMatch.milestones
            return ParsedIntent(
                intent = "CREATE_PROJECT",
                parameters = params
            )
        }

        // 11e. Segment 7: Time & Schedule (Daily Timetable)
        val scheduleMatch = extractScheduleBlock(text)
        if (scheduleMatch != null) {
            return ParsedIntent(
                intent = "CREATE_SCHEDULE_BLOCK",
                parameters = mapOf(
                    "title" to scheduleMatch.title,
                    "start_time" to scheduleMatch.startTime,
                    "end_time" to scheduleMatch.endTime,
                    "category" to scheduleMatch.category
                )
            )
        }

        // 11f. Segment 8: People & Relationships
        val personMatch = extractPerson(text)
        if (personMatch != null) {
            return ParsedIntent(
                intent = "CREATE_PERSON",
                parameters = mapOf(
                    "name" to personMatch.name,
                    "relation_type" to personMatch.relationType,
                    "phone" to personMatch.phone
                )
            )
        }
        val interactionMatch = extractInteraction(text)
        if (interactionMatch != null) {
            return ParsedIntent(
                intent = "LOG_INTERACTION",
                parameters = mapOf(
                    "person" to interactionMatch.first,
                    "note" to interactionMatch.second,
                    "interaction_type" to interactionMatch.third
                )
            )
        }

        // 11g. Segment 9: Health & Wellbeing (Hydration, Sleep, Mood)
        val hydrationMatch = extractHydration(text)
        if (hydrationMatch != null) {
            return ParsedIntent(
                intent = "LOG_HYDRATION",
                parameters = mapOf("amount_ml" to hydrationMatch.amountMl)
            )
        }

        val sleepMatch = extractSleep(text)
        if (sleepMatch != null) {
            return ParsedIntent(
                intent = "LOG_SLEEP",
                parameters = mapOf(
                    "bedtime" to sleepMatch.bedtime,
                    "waketime" to sleepMatch.waketime,
                    "duration_text" to sleepMatch.durationText,
                    "quality_rating" to sleepMatch.qualityRating,
                    "quality_label" to sleepMatch.qualityLabel
                )
            )
        }

        val moodMatch = extractMood(text)
        if (moodMatch != null) {
            return ParsedIntent(
                intent = "LOG_MOOD",
                parameters = mapOf(
                    "mood" to moodMatch.mood,
                    "energy_level" to moodMatch.energyLevel,
                    "note" to moodMatch.note
                )
            )
        }

        // 11h. Segment 10: Habits & Streaks
        val completeHabitMatch = extractCompleteHabit(text)
        if (completeHabitMatch != null) {
            return ParsedIntent(
                intent = "COMPLETE_HABIT",
                parameters = mapOf("name" to completeHabitMatch)
            )
        }

        val habitMatch = extractHabit(text)
        if (habitMatch != null) {
            return ParsedIntent(
                intent = "CREATE_HABIT",
                parameters = mapOf(
                    "name" to habitMatch.name,
                    "frequency" to habitMatch.frequency,
                    "reminder_time" to habitMatch.reminderTime,
                    "category" to habitMatch.category
                )
            )
        }

        // 11i. Segment 11: Reading & Knowledge Vault (Memory)
        val knowledgeMatch = extractKnowledgeVault(text)
        if (knowledgeMatch != null) {
            return ParsedIntent(
                intent = "SAVE_KNOWLEDGE",
                parameters = mapOf(
                    "title" to knowledgeMatch.title,
                    "content" to knowledgeMatch.content,
                    "category" to knowledgeMatch.category,
                    "is_core_memory" to knowledgeMatch.isCoreMemory
                )
            )
        }

        // 11j. Segment 12: Data Gathering & Raw Intake Hub
        val captureMatch = extractIntakeCapture(text)
        if (captureMatch != null) {
            return ParsedIntent(
                intent = "CAPTURE_INTAKE",
                parameters = mapOf(
                    "note_text" to captureMatch.noteText,
                    "category_tag" to captureMatch.categoryTag
                )
            )
        }

        // 11k. Segment 13: Attention & Priority Feed
        val ackAlertMatch = extractAttentionAcknowledge(text)
        if (ackAlertMatch != null) {
            return ParsedIntent(
                intent = "ACKNOWLEDGE_ATTENTION",
                parameters = mapOf("alert_id" to ackAlertMatch)
            )
        }

        val attentionCreateMatch = extractAttentionCreate(text)
        if (attentionCreateMatch != null) {
            return ParsedIntent(
                intent = "CREATE_ATTENTION",
                parameters = mapOf(
                    "title" to attentionCreateMatch.first,
                    "urgency" to attentionCreateMatch.second
                )
            )
        }

        // 11l. Segment 15: Safety & System Rules
        val ruleMatch = extractSystemRule(text)
        if (ruleMatch != null) {
            return ParsedIntent(
                intent = "CREATE_RULE",
                parameters = mapOf(
                    "rule_text" to ruleMatch.ruleText,
                    "enforcement_level" to ruleMatch.enforcementLevel
                )
            )
        }

        // 12. Explicit Task Creation
        val taskTitleMatch = extractTaskCreation(text)
        if (taskTitleMatch != null) {
            val (title, priority) = taskTitleMatch
            return ParsedIntent(
                intent = "CREATE_TASK",
                parameters = mapOf("title" to title, "priority" to priority)
            )
        }

        // 13. Actionable Imperatives (e.g. "buy groceries", "call electrician", "submit report")
        if (isActionableImperative(lower)) {
            val cleanTitle = text.replaceFirstChar { it.uppercase() }
            return ParsedIntent(
                intent = "CREATE_TASK",
                parameters = mapOf("title" to cleanTitle, "priority" to Priority.NORMAL)
            )
        }

        // 13.5. On-Device Conversational Needle Reasoning (Needle-3)
        if (isConversationalNeedleQuery(lower)) {
            return ParsedIntent(
                intent = "CONVERSATIONAL_REASONING",
                parameters = mapOf("query" to text)
            )
        }

        // 13.7 Explicit Missing Required Slot Guards (NEVER fall back to Morning Briefing on incomplete commands!)
        if (lower.matches(Regex("^(?:set|create|add|make|put)\\s+(?:an?\\s+)?(?:alarm|reminder|timer)(?:\\s+(?:for|to|called|named).*)?$")) ||
            lower == "remind me" || lower == "remind me to"
        ) {
            return ParsedIntent(
                intent = "MISSING_SLOT",
                parameters = mapOf(
                    "incomplete_intent" to "CREATE_ALARM",
                    "segment" to 6,
                    "table" to "alarms",
                    "missing_slot" to "alarm_time",
                    "original_utterance" to text
                ),
                isNegationOrClarification = true,
                confirmationPrompt = "Couldn't set alarm — what time should it ring?"
            )
        }
        val hasNumericAmount = Regex("\\d").containsMatchIn(text)
        if (!hasNumericAmount && (
                lower.matches(Regex("^(?:log|add|record)\\s+(?:an?\\s+)?(?:expense|transaction|spending).*")) ||
                lower.matches(Regex("^(?:spent|paid|cost)(?:\\s+(?:on|for))?\\b.*")) ||
                lower.matches(Regex("^(?:i\\s+)?(?:spent|paid|bought)\\s+.+$"))
            )
        ) {
            return ParsedIntent(
                intent = "MISSING_SLOT",
                parameters = mapOf(
                    "incomplete_intent" to "LOG_EXPENSE",
                    "segment" to 3,
                    "table" to "financial_records",
                    "missing_slot" to "amount",
                    "original_utterance" to text
                ),
                isNegationOrClarification = true,
                confirmationPrompt = "Couldn't log expense — how much did you spend?"
            )
        }

        // 14. Safe Fallback: NEVER turn random unrecognized phrases into tasks!
        return ParsedIntent(
            intent = "UNKNOWN",
            isNegationOrClarification = true,
            confirmationPrompt = "I heard '$text'. Did you want to create a task, set a reminder, or log an expense?"
        )
    }

    private fun isNegation(lower: String): Boolean {
        if (lower.contains("alarm") || lower.contains("timer") || lower.contains("ringing")) return false
        return lower.contains("don't") || lower.contains("do not") ||
                lower.contains("dont") || lower.contains("never mind") ||
                lower.contains("cancel that") || lower == "stop" ||
                lower.contains("please don't")
    }

    /**
     * Extracts financial transaction (Expense or Income) and automatically classifies
     * category, payment mode, and minor amounts.
     */
    fun extractFinance(text: String): FinancialMatch? {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()

        // 1. Check for Income / Credit expressions:
        // "received 50000 from salary", "got 200 cashback from gpay", "credited 1500 for refund", "earned 3000 consulting"
        val incomeRegex = Pattern.compile(
            "^(?:received|got|credited|credit|earned)\\s+(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)\\s*(k|thousand|lakh|bucks|rupees)?\\s*(?:from|for|as|in|towards)?\\s*(.+)?",
            Pattern.CASE_INSENSITIVE
        )
        val mIncome = incomeRegex.matcher(trimmed)
        if (mIncome.find()) {
            var rawAmount = mIncome.group(1)?.toDoubleOrNull() ?: return null
            val unit = mIncome.group(2)?.lowercase() ?: ""
            if (unit == "k" || unit == "thousand") rawAmount *= 1000.0
            if (unit == "lakh") rawAmount *= 100000.0

            var desc = mIncome.group(3)?.trim() ?: "Income"
            desc = desc.replace(Regex("^(?:from|for|as|in|towards)\\s+", RegexOption.IGNORE_CASE), "").trim()
            if (desc.isBlank()) desc = "Credit"

            val category = inferFinanceCategory(desc, type = "CREDIT")
            val amountMinor = (rawAmount * 100).toLong()
            return FinancialMatch(
                amountRupees = rawAmount,
                amountMinor = amountMinor,
                description = desc.replaceFirstChar { it.uppercase() },
                category = category,
                type = "CREDIT"
            )
        }

        // Explicit "salary of 50000 credited" or "cashback 200 received"
        val incomeNounRegex = Pattern.compile(
            "^(salary|cashback|refund|dividend|income)\\s+(?:of\\s+)?(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)\\s*(k|thousand|lakh|bucks|rupees)?\\s*(?:received|credited|got)?",
            Pattern.CASE_INSENSITIVE
        )
        val mNounIncome = incomeNounRegex.matcher(trimmed)
        if (mNounIncome.find()) {
            val noun = mNounIncome.group(1)?.trim() ?: "Income"
            var rawAmount = mNounIncome.group(2)?.toDoubleOrNull() ?: return null
            val unit = mNounIncome.group(3)?.lowercase() ?: ""
            if (unit == "k" || unit == "thousand") rawAmount *= 1000.0
            if (unit == "lakh") rawAmount *= 100000.0

            val category = inferFinanceCategory(noun, type = "CREDIT")
            val amountMinor = (rawAmount * 100).toLong()
            return FinancialMatch(
                amountRupees = rawAmount,
                amountMinor = amountMinor,
                description = noun.replaceFirstChar { it.uppercase() },
                category = category,
                type = "CREDIT"
            )
        }

        // 2. Check for Expense / Debit expressions:
        // "spent 45 in traveling", "spent 50 rupees on tea", "paid 1200 for electricity", "500 bucks on fuel"
        val expenseRegex = Pattern.compile(
            "(?:spent|paid|spend|log expense|bought|purchased|deducted)\\s+(?:rs\\.?|inr|₹|\\$)?\\s*(\\d+(?:\\.\\d+)?)\\s*(?:(k|thousand|lakh)\\s*)?(?:rupees?|rs\\.?|inr|₹|bucks|dollars?)?\\s*(?:on|for|in|towards|at|during)?\\s*(.+)?",
            Pattern.CASE_INSENSITIVE
        )
        val mExpense = expenseRegex.matcher(trimmed)
        if (mExpense.find()) {
            var rawAmount = mExpense.group(1)?.toDoubleOrNull() ?: return null
            val unit = mExpense.group(2)?.lowercase() ?: ""
            if (unit == "k" || unit == "thousand") rawAmount *= 1000.0
            if (unit == "lakh") rawAmount *= 100000.0

            var desc = mExpense.group(3)?.trim() ?: "General expense"
            desc = desc.replace(Regex("^(?:on|for|in|towards|at|during)\\s+", RegexOption.IGNORE_CASE), "").trim()
            if (desc.isBlank()) desc = "Expense"

            val category = inferFinanceCategory(desc, type = "DEBIT")
            val amountMinor = (rawAmount * 100).toLong()
            return FinancialMatch(
                amountRupees = rawAmount,
                amountMinor = amountMinor,
                description = desc.replaceFirstChar { it.uppercase() },
                category = category,
                type = "DEBIT"
            )
        }

        // "I bought groceries for 200", "paid electricity 1200", "ordered coffee for 150 rupees"
        val paidNounRegex = Pattern.compile(
            "^(?:i\\s+|we\\s+)?(?:paid|spent|bought|purchased|ordered|got)\\s+(.+?)\\s+(?:for|at|of|rs\\.?|inr|₹)\\s*(?:rs\\.?|inr|₹|\\$)?\\s*(\\d+(?:\\.\\d+)?)\\s*(?:(k|thousand|lakh)\\s*)?(?:bucks|rupees?|rs\\.?|inr|₹|dollars?)?$",
            Pattern.CASE_INSENSITIVE
        )
        val mPaidNoun = paidNounRegex.matcher(trimmed)
        if (mPaidNoun.find()) {
            var desc = mPaidNoun.group(1)?.trim() ?: "Expense"
            var rawAmount = mPaidNoun.group(2)?.toDoubleOrNull() ?: return null
            val unit = mPaidNoun.group(3)?.lowercase() ?: ""
            if (unit == "k" || unit == "thousand") rawAmount *= 1000.0
            if (unit == "lakh") rawAmount *= 100000.0

            val category = inferFinanceCategory(desc, type = "DEBIT")
            val amountMinor = (rawAmount * 100).toLong()
            return FinancialMatch(
                amountRupees = rawAmount,
                amountMinor = amountMinor,
                description = desc.replaceFirstChar { it.uppercase() },
                category = category,
                type = "DEBIT"
            )
        }

        // "coffee cost 120"
        val costRegex = Pattern.compile(
            "^(.+?)\\s+cost(?:s)?\\s+(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)\\s*(k|thousand|bucks|rupees)?$",
            Pattern.CASE_INSENSITIVE
        )
        val mCost = costRegex.matcher(trimmed)
        if (mCost.find()) {
            var desc = mCost.group(1)?.trim() ?: "Expense"
            var rawAmount = mCost.group(2)?.toDoubleOrNull() ?: return null
            val unit = mCost.group(3)?.lowercase() ?: ""
            if (unit == "k" || unit == "thousand") rawAmount *= 1000.0

            val category = inferFinanceCategory(desc, type = "DEBIT")
            val amountMinor = (rawAmount * 100).toLong()
            return FinancialMatch(
                amountRupees = rawAmount,
                amountMinor = amountMinor,
                description = desc.replaceFirstChar { it.uppercase() },
                category = category,
                type = "DEBIT"
            )
        }

        // 3. Chinese Finance Patterns:
        // "花了50元买咖啡", "花费100块打车", "支出200元", "买咖啡花了50元"
        val zhExpRegex = Pattern.compile("^(?:花了|花费|支出|消费)\\s*(\\d+(?:\\.\\d+)?)\\s*(?:元|块|块钱|rmb|cny)?(?:\\s*(?:在|买|用于|到)?\\s*(.+))?$", Pattern.CASE_INSENSITIVE)
        val mZhExp = zhExpRegex.matcher(trimmed)
        if (mZhExp.find()) {
            val amt = mZhExp.group(1)?.toDoubleOrNull() ?: 0.0
            val desc = mZhExp.group(2)?.trim()?.ifBlank { "支出" } ?: "支出"
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        val zhBuyRegex = Pattern.compile("^(?:买|购买|购入)\\s*(.+?)\\s*(?:花了|用去|用了)\\s*(\\d+(?:\\.\\d+)?)\\s*(?:元|块)?$", Pattern.CASE_INSENSITIVE)
        val mZhBuy = zhBuyRegex.matcher(trimmed)
        if (mZhBuy.find()) {
            val desc = mZhBuy.group(1)?.trim() ?: "购物"
            val amt = mZhBuy.group(2)?.toDoubleOrNull() ?: 0.0
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        // 4. Russian Finance Patterns:
        // "потратил 500 рублей на такси", "купил кофе за 250 рублей", "расход 1000 на продукты"
        val ruExpRegex = Pattern.compile("^(?:потратил|заплатил|купил|оплатил|расход|списано)\\s*(\\d+(?:\\.\\d+)?)\\s*(рублей|руб\\.?|₽|к|k|тысяч|тыс)?(?:\\s*(?:на|за|для)?\\s*(.+))?$", Pattern.CASE_INSENSITIVE)
        val mRuExp = ruExpRegex.matcher(trimmed)
        if (mRuExp.find()) {
            var amt = mRuExp.group(1)?.toDoubleOrNull() ?: 0.0
            val unit = mRuExp.group(2)?.trim()?.lowercase() ?: ""
            if (unit == "к" || unit == "k" || unit.startsWith("тыс")) amt *= 1000.0
            val desc = mRuExp.group(3)?.trim()?.ifBlank { "Расход" } ?: "Расход"
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        val ruBuyRegex = Pattern.compile("^(?:купил|оплатил)\\s*(.+?)\\s*(?:за|на сумму)\\s*(\\d+(?:\\.\\d+)?)\\s*(?:рублей|руб\\.?|₽)?$", Pattern.CASE_INSENSITIVE)
        val mRuBuy = ruBuyRegex.matcher(trimmed)
        if (mRuBuy.find()) {
            val desc = mRuBuy.group(1)?.trim() ?: "Покупка"
            val amt = mRuBuy.group(2)?.toDoubleOrNull() ?: 0.0
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        val ruIncRegex = Pattern.compile("^(?:получил|заработал|пришло)\\s*(\\d+(?:\\.\\d+)?)\\s*(рублей|руб\\.?|₽|к|k|тысяч|тыс)?(?:\\s*(?:от|за|с)?\\s*(.+))?$", Pattern.CASE_INSENSITIVE)
        val mRuInc = ruIncRegex.matcher(trimmed)
        if (mRuInc.find()) {
            var amt = mRuInc.group(1)?.toDoubleOrNull() ?: 0.0
            val unit = mRuInc.group(2)?.trim()?.lowercase() ?: ""
            if (unit == "к" || unit == "k" || unit.startsWith("тыс")) amt *= 1000.0
            val desc = mRuInc.group(3)?.trim()?.ifBlank { "Доход" } ?: "Доход"
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "CREDIT"),
                type = "CREDIT"
            )
        }

        // 5. Hindi / Hinglish Finance Patterns:
        // "500 rupaye lunch pe kharch kiye", "kharcha hua 200 chai pe", "spent 300 on petrol"
        val hiExpRegex = Pattern.compile("^(?:kharch kiye|kharcha hua|diye|diya|bhara)\\s*(\\d+(?:\\.\\d+)?)\\s*(?:rupaye|rs|₹)?(?:\\s*(?:pe|par|for)?\\s*(.+))?$", Pattern.CASE_INSENSITIVE)
        val mHiExp = hiExpRegex.matcher(trimmed)
        if (mHiExp.find()) {
            val amt = mHiExp.group(1)?.toDoubleOrNull() ?: 0.0
            val desc = mHiExp.group(2)?.trim()?.ifBlank { "Kharcha" } ?: "Kharcha"
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        val hiSuffRegex = Pattern.compile("^(\\d+(?:\\.\\d+)?)\\s*(?:rupaye|rs|₹)?\\s*(.+?)\\s*(?:pe|par)\\s*(?:kharch kiye|kharcha|diye)$", Pattern.CASE_INSENSITIVE)
        val mHiSuff = hiSuffRegex.matcher(trimmed)
        if (mHiSuff.find()) {
            val amt = mHiSuff.group(1)?.toDoubleOrNull() ?: 0.0
            val desc = mHiSuff.group(2)?.trim() ?: "Kharcha"
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc,
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        // 6. Accent & Slang Financial Patterns:
        // "spen 50 bucks on fuel", "drop 30 on coffee", "blew 40 on boba", "chuck 250 into petrol"
        val slangExpRegex = Pattern.compile("^(?:spen|spend|drop|chuck|blow|blew|put)\\s+(?:rs\\.?|inr|₹|\\$)?\\s*(\\d+(?:\\.\\d+)?)\\s*(?:bucks|rupees|dollars)?\\s*(?:on|for|in|into|towards)\\s+(.+)$", Pattern.CASE_INSENSITIVE)
        val mSlang = slangExpRegex.matcher(trimmed)
        if (mSlang.find()) {
            val amt = mSlang.group(1)?.toDoubleOrNull() ?: 0.0
            val desc = mSlang.group(2)?.trim() ?: "Expense"
            return FinancialMatch(
                amountRupees = amt,
                amountMinor = (amt * 100).toLong(),
                description = desc.replaceFirstChar { it.uppercase() },
                category = inferFinanceCategory(desc, "DEBIT"),
                type = "DEBIT"
            )
        }

        return null
    }

    /**
     * Intelligent Category Classifier for Finance.
     * Evaluates semantic keywords across English, Chinese, Russian, and Hindi.
     */
    fun inferFinanceCategory(description: String, type: String = "DEBIT"): String {
        val lower = description.lowercase()

        // Transportation
        if (lower.contains(Regex("\\b(traveling|travel|travelling|auto|cab|taxi|uber|ola|bus|train|flight|airline|metro|petrol|diesel|fuel|toll|fastag|parking|commute|transit|rickshaw)\\b")) ||
            lower.contains("такси") || lower.contains("метро") || lower.contains("бензин") || lower.contains("билет") ||
            lower.contains("打车") || lower.contains("地铁") || lower.contains("加油") || lower.contains("公交") ||
            lower.contains("petrol") || lower.contains("gaadi")) {
            return "Transportation"
        }

        // Food & Dining
        if (lower.contains(Regex("\\b(food|lunch|dinner|breakfast|brunch|snacks?|coffee|cafe|tea|chai|swiggy|zomato|groceries|grocery|vegetables?|veggies?|fruits?|milk|bread|restaurant|bistro|burger|pizza|bakery|dining|meal|drinks?|barista|boba)\\b")) ||
            lower.contains("кофе") || lower.contains("обед") || lower.contains("ужин") || lower.contains("продукты") || lower.contains("еда") ||
            lower.contains("咖啡") || lower.contains("午餐") || lower.contains("晚餐") || lower.contains("奶茶") || lower.contains("水果") ||
            lower.contains("khana") || lower.contains("chai") || lower.contains("nashta")) {
            return "Food & Dining"
        }

        // Utilities & Bills
        if (lower.contains(Regex("\\b(electricity|electric|power|water|internet|wifi|broadband|mobile|recharge|phone|sim|gas|cylinder|lpg|rent|maintenance|bills?|dth|tv|society)\\b")) ||
            lower.contains("аренда") || lower.contains("жкх") || lower.contains("интернет") || lower.contains("свет") ||
            lower.contains("电费") || lower.contains("话费") || lower.contains("房租") || lower.contains("网费") ||
            lower.contains("bijli") || lower.contains("kiraya")) {
            return "Utilities & Bills"
        }

        // Shopping
        if (lower.contains(Regex("\\b(clothes|clothing|shoes?|shirt|pants?|dress|amazon|flipkart|myntra|mall|electronics|gadgets?|laptop|phone case|shopping|purchases?|market|supermarket|store|apparel)\\b")) ||
            lower.contains("одежда") || lower.contains("магазин") || lower.contains("покупки") ||
            lower.contains("衣服") || lower.contains("购物") || lower.contains("商场") ||
            lower.contains("kapde") || lower.contains("kharidari")) {
            return "Shopping"
        }

        // Health & Medical
        if (lower.contains(Regex("\\b(medicines?|meds|pills?|doctor|physician|pharmacy|chemist|clinic|tests?|hospital|gym|fitness|workout|supplements?|vitamins?|dentist|medical|health|pharma)\\b")) ||
            lower.contains("аптека") || lower.contains("врач") || lower.contains("лекарства") ||
            lower.contains("药品") || lower.contains("医院") || lower.contains("看病") ||
            lower.contains("dawai") || lower.contains("doctor")) {
            return "Health & Medical"
        }

        // Entertainment
        if (lower.contains(Regex("\\b(movies?|cinema|theatre|netflix|prime|hotstar|games?|gaming|party|outing|concert|shows?|club|pub|weekend|subscriptions?|entertainment)\\b")) ||
            lower.contains("кино") || lower.contains("фильм") || lower.contains("игра") ||
            lower.contains("电影") || lower.contains("游戏") || lower.contains("娱乐")) {
            return "Entertainment"
        }

        // Salary & Income
        if (type == "CREDIT" || lower.contains(Regex("\\b(salary|stipend|consulting|bonus|freelance|dividends?|interest|cashback|refund|client|wage|income)\\b")) ||
            lower.contains("зарплата") || lower.contains("доход") || lower.contains("премия") ||
            lower.contains("工资") || lower.contains("收入") || lower.contains("奖金") ||
            lower.contains("tankhwah") || lower.contains("kamai")) {
            return "Salary & Income"
        }

        return "General"
    }

    /**
     * Extracts journal/diary content and auto-infers mood and category tags.
     */
    fun extractJournalNote(text: String): JournalMatch? {
        val pattern = Pattern.compile("^(?:file (?:this |a )?log|create (?:a )?(?:general|journal) entry|create (?:a )?diary entry|log (?:a )?(?:journal|diary|log|note)|take a note|save note|note|journal entry|journal|diary entry|diary|write down|record (?:a )?(?:journal|diary))[:\\s]+(.+)", Pattern.CASE_INSENSITIVE)
        val m = pattern.matcher(text)
        if (m.find()) {
            val content = m.group(1)?.trim() ?: return null
            val mood = inferJournalMood(content)
            val category = inferJournalCategory(content)
            val title = generateJournalTitle(content)
            return JournalMatch(
                content = content,
                title = title,
                mood = mood,
                category = category
            )
        }
        return null
    }

    fun inferJournalMood(text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains(Regex("\\b(focused|focus|productive|deep work|concentrated|locked in|clarity|sprint)\\b")) -> "Focused"
            lower.contains(Regex("\\b(energized|energetic|excited|inspired|motivated|pumped|enthusiastic|breakthrough)\\b")) -> "Energized"
            lower.contains(Regex("\\b(calm|peaceful|relaxed|serene|quiet|chill|mindful|zen)\\b")) -> "Calm"
            lower.contains(Regex("\\b(grateful|thankful|blessed|appreciation|gratitude|thank)\\b")) -> "Grateful"
            lower.contains(Regex("\\b(tired|exhausted|sleepy|fatigued|drained|low energy|burnout|rough day)\\b")) -> "Tired"
            else -> "Reflective"
        }
    }

    fun inferJournalCategory(text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains(Regex("\\b(work|project|code|architecture|client|meeting|office|bug|feature|release|deadline|sprint|task|engineering|report|presentation)\\b")) -> "Work"
            lower.contains(Regex("\\b(health|workout|gym|run|running|diet|sleep|fitness|walk|doctor|body|exercise|meds|meditation)\\b")) -> "Health"
            lower.contains(Regex("\\b(idea|ideas|concept|plan|innovation|brainstorm|future|vision|startup|thought|notes?)\\b")) -> "Ideas"
            lower.contains(Regex("\\b(personal|family|mom|dad|friend|relationship|home|life|travel|trip|day off|weekend|feeling|happy|sad|tired|chill)\\b")) -> "Personal"
            lower.contains(Regex("\\b(grateful|thankful|gratitude|blessed|appreciation)\\b")) -> "Gratitude"
            lower.contains(Regex("\\b(milestone|achieved|finished|launched|goal met|celebration|completed)\\b")) -> "Milestones"
            else -> "Personal"
        }
    }

    fun generateJournalTitle(content: String): String {
        val clean = content.trim().replace(Regex("^(?:today|i am|feeling)\\s+", RegexOption.IGNORE_CASE), "")
        val words = clean.split(Regex("\\s+"))
        val titleWords = words.take(5).joinToString(" ")
        return if (titleWords.length > 35) {
            titleWords.take(32) + "..."
        } else {
            titleWords
        }.replaceFirstChar { it.uppercase() }
    }

    fun extractReminderPublic(text: String): Pair<String, Long>? = extractReminder(text)

    private fun computeNaturalDayWindowEpochMs(phrase: String): Long {
        val lower = phrase.lowercase().trim()
        val cal = java.util.Calendar.getInstance()
        val nowMs = System.currentTimeMillis()
        cal.timeInMillis = nowMs
        val isTomorrow = lower.contains("tomorrow")
        if (isTomorrow) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        val (hour24, minute) = when {
            lower.contains("morning") -> 8 to 0
            lower.contains("afternoon") -> 14 to 0
            lower.contains("evening") -> 18 to 0
            lower.contains("night") || lower.contains("tonight") -> 21 to 0
            else -> 9 to 0
        }
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour24)
        cal.set(java.util.Calendar.MINUTE, minute)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        if (!isTomorrow && cal.timeInMillis <= nowMs) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    private fun extractReminder(text: String): Pair<String, Long>? {
        // 0. Natural Day/Time-of-day: "remind me tomorrow morning to call mom", "remind me tonight to take meds"
        val natTimeFirst = Pattern.compile(
            "(?:remind me|set a reminder|set an? alarm|alert me)\\s+(?:for\\s+|on\\s+)?(tomorrow(?:\\s+(?:morning|afternoon|evening|night))?|tonight|this evening|this morning|today morning|today evening)\\s+(?:regarding|about|for|to)\\s+(.+)",
            Pattern.CASE_INSENSITIVE
        ).matcher(text.trim())
        if (natTimeFirst.find()) {
            val timePhrase = natTimeFirst.group(1) ?: "tomorrow morning"
            val label = cleanReminderLabel(natTimeFirst.group(2) ?: "Reminder")
            return Pair(label, computeNaturalDayWindowEpochMs(timePhrase))
        }

        val natActionFirst = Pattern.compile(
            "(?:remind me to|set a reminder to)\\s+(.+?)\\s+(tomorrow(?:\\s+(?:morning|afternoon|evening|night))?|tonight|this evening|this morning)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(text.trim())
        if (natActionFirst.find()) {
            val label = cleanReminderLabel(natActionFirst.group(1) ?: "Reminder")
            val timePhrase = natActionFirst.group(2) ?: "tomorrow morning"
            return Pair(label, computeNaturalDayWindowEpochMs(timePhrase))
        }

        // 1. Relative: "remind me in 30 minutes to take medicine", "in 1 hour about meeting"
        val relPattern = Pattern.compile("(?:remind me in|alert me in|in)\\s+(\\d+)\\s*(minute|minutes|min|mins|hour|hours)\\s+(?:to\\s+|about\\s+|for\\s+|regarding\\s+)?(.+)", Pattern.CASE_INSENSITIVE)
        val mRel = relPattern.matcher(text)
        if (mRel.find()) {
            val amount = mRel.group(1)?.toLongOrNull() ?: 10L
            val unit = mRel.group(2)?.lowercase() ?: "minute"
            var label = mRel.group(3)?.trim() ?: "Reminder"
            label = cleanReminderLabel(label)
            val ms = if (unit.startsWith("hour")) amount * 3600000L else amount * 60000L
            return Pair(label, System.currentTimeMillis() + ms)
        }

        // 2. Time-First: "remind me at 5 PM regarding a team meeting", "set a reminder at 5:30 PM for team meeting", "remind me for 5 PM to call mom"
        val timeFirstPattern = Pattern.compile("(?:remind me|set a reminder|set an? alarm|alert me)\\s+(?:at|for)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\s+(?:regarding|about|for|to)\\s+(.+)", Pattern.CASE_INSENSITIVE)
        val mTimeFirst = timeFirstPattern.matcher(text)
        if (mTimeFirst.find()) {
            val hour = mTimeFirst.group(1)?.toIntOrNull() ?: 8
            val min = mTimeFirst.group(2)?.toIntOrNull() ?: 0
            val amPm = mTimeFirst.group(3) ?: ""
            var label = mTimeFirst.group(4)?.trim() ?: "Reminder"
            label = cleanReminderLabel(label)
            return Pair(label, computeAlarmEpochMs(hour, min, amPm))
        }

        // 3. Action-First: "remind me to call mom at 5 PM", "set a reminder to submit code at 4:30 PM"
        val actionFirstPattern = Pattern.compile("(?:remind me to|set a reminder to)\\s+(.+?)\\s+(?:at|for)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?$", Pattern.CASE_INSENSITIVE)
        val mActionFirst = actionFirstPattern.matcher(text)
        if (mActionFirst.find()) {
            var label = mActionFirst.group(1)?.trim() ?: "Reminder"
            val hour = mActionFirst.group(2)?.toIntOrNull() ?: 8
            val min = mActionFirst.group(3)?.toIntOrNull() ?: 0
            val amPm = mActionFirst.group(4) ?: ""
            label = cleanReminderLabel(label)
            return Pair(label, computeAlarmEpochMs(hour, min, amPm))
        }

        // 4. Alarm-style: "set an alarm for 6:30 AM", "create an alarm for 7 am", "wake me up at 6 AM", "set alarm at 7 AM called Workout"
        val alarmPattern = Pattern.compile("(?:(?:create|set|schedule|add)\\s+an?\\s+alarm(?:\\s+(?:for|at))?|(?:create|set|schedule|add)?\\s*alarm\\s+(?:for|at)|wake me up at|wake me at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?(?:\\s+(?:for|to|called|titled)\\s+(.+))?", Pattern.CASE_INSENSITIVE)
        val mAlarm = alarmPattern.matcher(text)
        if (mAlarm.find()) {
            val hour = mAlarm.group(1)?.toIntOrNull() ?: 7
            val min = mAlarm.group(2)?.toIntOrNull() ?: 0
            val amPm = mAlarm.group(3) ?: ""
            var label = mAlarm.group(4)?.trim() ?: "Alarm"
            label = cleanReminderLabel(label)
            return Pair(label, computeAlarmEpochMs(hour, min, amPm))
        }

        // 4. Multilingual & Accents (Chinese, Russian, Hindi, Phonetic Slips)
        // Chinese: "定个早上7点的闹钟", "设个闹钟下午三点", "提醒我三点开会"
        val zhAlarmPattern = Pattern.compile("^(?:定个|设个|设置)?\\s*(.+?)\\s*(?:的闹钟|闹钟)$|^(?:定个闹钟|设个闹钟|设置闹钟|闹钟|提醒我)\\s*[:：]?\\s*(.+)$", Pattern.CASE_INSENSITIVE)
        val mZhAlarm = zhAlarmPattern.matcher(text.trim())
        if (mZhAlarm.find()) {
            val label = (mZhAlarm.group(1) ?: mZhAlarm.group(2))?.trim() ?: "闹钟"
            return Pair(label, System.currentTimeMillis() + 3600000L)
        }

        // Russian: "поставь будильник на 7 утра", "напомни мне в 5 вечера"
        val ruAlarmPattern = Pattern.compile("^(?:поставь будильник|разбуди меня|будильник|напомни мне)\\s*(?:на|в)?\\s*(.+)$", Pattern.CASE_INSENSITIVE)
        val mRuAlarm = ruAlarmPattern.matcher(text.trim())
        if (mRuAlarm.find()) {
            val label = mRuAlarm.group(1)?.trim() ?: "Будильник"
            return Pair(label, System.currentTimeMillis() + 3600000L)
        }

        // Hindi: "subah 7 baje ka alarm lagao", "7 baje ka alarm"
        val hiAlarmPattern = Pattern.compile("^(.+?)\\s*(?:ka alarm lagao|alarm lagao|baje jagao|ka alarm)$", Pattern.CASE_INSENSITIVE)
        val mHiAlarm = hiAlarmPattern.matcher(text.trim())
        if (mHiAlarm.find()) {
            val label = mHiAlarm.group(1)?.trim() ?: "Alarm"
            return Pair(label, System.currentTimeMillis() + 3600000L)
        }

        return null
    }

    fun isInterrogativeQuery(rawInput: String): Boolean {
        val lower = stripWakeWord(rawInput).lowercase().trim()
        if (rawInput.trim().endsWith("?")) return true
        if (lower.matches(Regex("^(?:create|add|ad|crate|new|make|mark|complete|finish|delete|cancel)\\b.*"))) {
            return false
        }
        return lower.startsWith("what") || lower.startsWith("which") ||
                lower.startsWith("how") || lower.startsWith("when") ||
                lower.startsWith("where") || lower.startsWith("who") ||
                lower.startsWith("show") || lower.startsWith("list") ||
                lower.startsWith("tell me") || lower.startsWith("do i have") ||
                lower.startsWith("are there") || lower.startsWith("any ") ||
                Regex("\\b(what|show|list|do i have|how much|tell me)\\b").containsMatchIn(lower) ||
                lower.contains("pending")
    }

    fun interrogativeQueryGuard(lower: String, text: String): ParsedIntent? {
        val cleanLower = lower.lowercase().trim()
        if (!isInterrogativeQuery(cleanLower) && !cleanLower.endsWith("?") && !text.endsWith("?")) {
            return null
        }

        // 1. Finance queries (check before tasks so "spending" is not caught by "pending")
        if (cleanLower.contains(Regex("\\b(account\\s+balance|bank\\s+balance|account\\s+balances|finance\\s+accounts?)\\b")) ||
            cleanLower.matches(Regex("^(?:what is|what's|show|check|tell me)\\s+(?:my\\s+)?(?:account\\s+|bank\\s+)?balance\\??$"))
        ) {
            return ParsedIntent(
                intent = "MATRIX_LIST",
                parameters = mapOf("segment" to 4, "table" to "finance_accounts")
            )
        }
        if (cleanLower.contains(Regex("\\b(spend|spent|expense|expenses|spending|cost|costs|money|budget|balance)\\b"))) {
            return ParsedIntent("SUMMARIZE_EXPENSES")
        }

        // 2. Specific task search query: "what tasks mention X", "find tasks about X", "search tasks for X"
        val taskSearchMatch = Pattern.compile("^(?:what tasks mention|search tasks for|find tasks about|find task about|find tasks containing|tasks mentioning|tasks about)\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (taskSearchMatch.find()) {
            val q = taskSearchMatch.group(1)?.trim()?.removeSuffix("?") ?: ""
            if (q.isNotBlank()) {
                return ParsedIntent("SEARCH_TASKS", parameters = mapOf("query" to q))
            }
        }

        // 2b. Task queries: "what are all the pending tasks today", "what tasks do i have", "show completed tasks"
        if (cleanLower.contains(Regex("\\b(tasks?|todos?|pending|to do|to-do|work|agenda|unfinished)\\b")) ||
            cleanLower.contains("what do i need to do") || cleanLower.contains("what do i have to do") ||
            cleanLower.contains("what have i finished") || cleanLower.contains("do i have any tasks") ||
            cleanLower.contains("what are all pending") || cleanLower.contains("what are pending") ||
            cleanLower.contains("what all pending") || cleanLower.contains("show all pending") ||
            cleanLower.contains("list all pending") || cleanLower.contains("list tasks")) {
            if (cleanLower.contains("completed") || cleanLower.contains("finished") || cleanLower.contains("done")) {
                return ParsedIntent("LIST_COMPLETED_TASKS")
            }
            return ParsedIntent("LIST_PENDING_TASKS")
        }

        // 3. Alarm / Reminder queries: "what reminders do i have", "show alarms", "list reminders"
        if (cleanLower.contains(Regex("\\b(alarms?|reminders?|timers?)\\b"))) {
            return ParsedIntent("LIST_ALARMS")
        }

        // 3b. Intake Hub queries (must run BEFORE generic "notes?" in Journal!)
        if (cleanLower.contains("intake") || cleanLower.contains("raw capture") || cleanLower.contains("unprocessed")) {
            return ParsedIntent("LIST_INTAKE")
        }

        // 3c. Explicit Knowledge Vault queries (must run BEFORE generic "notes?" in Journal!)
        val explicitVaultSearch = Pattern.compile("^(?:what did i note about|search vault for|search memory for|search notes for|find notes about|find my note about|find note about)\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (explicitVaultSearch.find()) {
            val q = explicitVaultSearch.group(1)?.trim()?.removeSuffix("?") ?: ""
            if (q.isNotBlank()) {
                return ParsedIntent("QUERY_KNOWLEDGE", parameters = mapOf("query" to q))
            }
        }
        if (cleanLower.contains("knowledge vault") || cleanLower == "show vault" || cleanLower == "list vault") {
            return ParsedIntent("QUERY_KNOWLEDGE", parameters = mapOf("query" to ""))
        }

        // 3d. Health & Wellbeing queries (must run BEFORE generic "log" in Journal!)
        if (cleanLower.contains("water") || cleanLower.contains("hydration")) {
            return ParsedIntent("GET_HYDRATION")
        }
        if (cleanLower.contains("sleep") && (cleanLower.contains("how") || cleanLower.contains("show") || cleanLower.contains("list") || cleanLower.contains("history") || cleanLower.contains("log"))) {
            return ParsedIntent("LIST_SLEEP")
        }
        if (cleanLower.contains("mood") && (cleanLower.contains("how") || cleanLower.contains("show") || cleanLower.contains("list") || cleanLower.contains("history") || cleanLower.contains("log"))) {
            return ParsedIntent("LIST_MOODS")
        }

        // 4. Journal / Diary queries: "show notes", "what did i journal", "read notes"
        if (cleanLower.contains(Regex("\\b(notes?|journal|diary|log)\\b")) && !cleanLower.contains("audit") && !cleanLower.contains("activity log")) {
            return ParsedIntent("LIST_JOURNAL")
        }

        // 5. Goal queries
        if (cleanLower.contains(Regex("\\b(goals?)\\b"))) {
            return ParsedIntent("LIST_GOALS")
        }

        // 6. Specific Project Status query
        val projectStatusMatch = Pattern.compile(
            "^(?:what is the status of|what's the status of|how is project|status of project|progress of project|check project|milestones for project|milestones for)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(text)
        if (projectStatusMatch.find()) {
            val pName = projectStatusMatch.group(1)?.trim()?.removePrefix("project ") ?: ""
            return ParsedIntent("GET_PROJECT_STATUS", parameters = mapOf("project_name" to pName, "name" to pName))
        }

        // 7. Project queries
        if (cleanLower.contains(Regex("\\b(projects?)\\b"))) {
            return ParsedIntent("LIST_PROJECTS")
        }

        // 7b. Schedule block query: "what is scheduled", "show schedule blocks", "show timetable"
        if (cleanLower.contains("timetable") || cleanLower.contains("schedule block") || cleanLower.contains("daily timetable")) {
            return ParsedIntent("LIST_SCHEDULE")
        }

        // 8. People queries: "who are my contacts", "list people", "show contacts", "list friends"
        if (cleanLower.contains(Regex("\\b(contacts?|people|friends?|colleagues?)\\b")) && !cleanLower.contains("call ") && !cleanLower.contains("email ") && !cleanLower.contains("add ")) {
            return ParsedIntent("LIST_PEOPLE")
        }

        // 10. Habit queries
        if (cleanLower.contains(Regex("\\b(habits?|streaks?)\\b"))) {
            return ParsedIntent("LIST_HABITS")
        }

        // 11. Daily briefing / schedule queries before generic "what is my ..." vault lookup
        if (cleanLower.contains(Regex("\\b(briefing|morning summary|daily summary|summary|schedule)\\b"))) {
            return ParsedIntent("DAILY_BRIEFING")
        }

        // 11b. Generic "what is my / where is my" Knowledge Vault lookup (after schedule/briefing/domain queries)
        val genericVaultSearch = Pattern.compile("^(?:what is my|where is my)\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (genericVaultSearch.find()) {
            val q = genericVaultSearch.group(1)?.trim()?.removeSuffix("?") ?: ""
            if (q.isNotBlank()) {
                return ParsedIntent("QUERY_KNOWLEDGE", parameters = mapOf("query" to q))
            }
        }

        // 13. Attention & Alerts queries
        if (cleanLower.contains("attention") || cleanLower.contains(Regex("\\b(alerts?|priority feed)\\b"))) {
            return ParsedIntent("LIST_ATTENTION")
        }

        // 15. Rules queries
        if (cleanLower.contains("rules") || cleanLower.contains("safety rules") || cleanLower.contains("system rules")) {
            return ParsedIntent("LIST_RULES")
        }

        // 16. Audit queries
        if (cleanLower.contains("audit") || cleanLower.contains("action history") || cleanLower.contains("activity log")) {
            return ParsedIntent("LIST_AUDIT")
        }

        // 8. On-Device Conversational Needle Reasoning (Needle-3)
        if (isConversationalNeedleQuery(cleanLower)) {
            return ParsedIntent(
                intent = "CONVERSATIONAL_REASONING",
                parameters = mapOf("query" to text)
            )
        }

        // Unhandled queries should NEVER be made into tasks!
        return ParsedIntent(
            intent = "UNKNOWN",
            isNegationOrClarification = true,
            confirmationPrompt = "I heard '$text'. I manage tasks, reminders, expenses, journal notes, and daily briefings. Which would you like?"
        )
    }

    fun isConversationalNeedleQuery(lower: String): Boolean {
        return lower.contains("focus on next") || lower.contains("reality check") ||
                lower.contains("how am i doing") || lower.contains("blindspot") ||
                lower.contains("what am i missing") || lower.contains("can i afford") ||
                lower.contains("afford dinner") || lower.contains("advise me") ||
                lower.contains("what should i do next") || lower.contains("who are you") ||
                lower.contains("what are you") || lower.contains("talk to me") ||
                lower.contains("what can you do") || lower.contains("give me advice") ||
                lower == "hello" || lower == "hey dexter" || lower == "how are you" ||
                lower.contains("performance audit") || lower.contains("check in on me")
    }

    private fun cleanReminderLabel(raw: String): String {
        var clean = raw.trim().replace(Regex("^(?:regarding|about|for|to)\\s+", RegexOption.IGNORE_CASE), "")
        if (clean.isBlank()) clean = "Reminder"
        return clean.replaceFirstChar { it.uppercase() }
    }

    private fun computeAlarmEpochMs(hour: Int, minute: Int, amPm: String): Long {
        val nowMs = System.currentTimeMillis()
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = nowMs
        var hour24 = hour
        val ap = amPm.lowercase().trim()
        if (ap == "pm" && hour24 < 12) hour24 += 12
        if (ap == "am" && hour24 == 12) hour24 = 0
        if (ap.isEmpty() && hour24 in 1..7 && cal.get(java.util.Calendar.HOUR_OF_DAY) >= 12) {
            hour24 += 12
        }

        cal.set(java.util.Calendar.HOUR_OF_DAY, hour24)
        cal.set(java.util.Calendar.MINUTE, minute)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)

        if (cal.timeInMillis <= nowMs) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    fun isActionableImperative(lower: String): Boolean {
        if (lower.startsWith("complete ") || lower.startsWith("finish ") || lower.startsWith("cancel ") || lower.startsWith("mark ")) {
            if (lower.contains("task") || lower.contains("alarm") || lower.contains("reminder") || lower.contains("milestone") || lower.contains("this") || lower.contains("done")) {
                return false
            }
        }
        val actionVerbs = listOf(
            "buy", "purchase", "call", "email", "message", "send", "submit", "pay",
            "clean", "prepare", "order", "book", "schedule", "check", "fix", "repair",
            "read", "write", "study", "review", "pick up", "bring", "finish", "complete",
            "organize", "update", "cancel"
        )
        return actionVerbs.any { lower.startsWith("$it ") || lower == it }
    }

    fun extractGoal(text: String): ParsedGoal? {
        val trimmed = text.trim()
        val patterns = listOf(
            "^(?:set an?|create an?|new|add)\\s+(health|fitness|education|learning|work|career|financial|finance|personal|wellbeing|lifestyle)\\s+goal(?::|\\s+to|\\s+is\\s+to|\\s+)?\\s+(.+)$",
            "^(?:set a goal to|set goal to|create a goal to|create goal:?|new goal:?|add goal:?|my goal is to)\\s+(.+)$",
            "^(?:设定目标|新建目标|目标是?|设立目标)\\s*[:：]?\\s*(.+)$",
            "^(?:поставь цель|новая цель|создай цель|цель)\\s*[:]?\\s*(.+)$"
        )

        var explicitCategory: String? = null
        var rawContent: String? = null

        val p1 = Pattern.compile(patterns[0], Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p1.find()) {
            explicitCategory = normalizeGoalCategory(p1.group(1))
            rawContent = p1.group(2)?.trim()
        } else {
            val p2 = Pattern.compile(patterns[1], Pattern.CASE_INSENSITIVE).matcher(trimmed)
            if (p2.find()) {
                rawContent = p2.group(1)?.trim()
            } else {
                val p3 = Pattern.compile(patterns[2], Pattern.CASE_INSENSITIVE).matcher(trimmed)
                if (p3.find()) {
                    rawContent = p3.group(1)?.trim()
                } else {
                    val p4 = Pattern.compile(patterns[3], Pattern.CASE_INSENSITIVE).matcher(trimmed)
                    if (p4.find()) {
                        rawContent = p4.group(1)?.trim()
                    }
                }
            }
        }

        if (rawContent == null || rawContent.isBlank()) return null

        var working = rawContent

        // 1. Check for trailing category: e.g. "in education", "in health", "category work"
        val catSuffixPattern = Pattern.compile("\\s+(?:in|for|under|category)\\s+(health|fitness|education|learning|work|career|financial|finance|personal|wellbeing|lifestyle)$", Pattern.CASE_INSENSITIVE)
        val catSuffixMatcher = catSuffixPattern.matcher(working)
        if (catSuffixMatcher.find()) {
            if (explicitCategory == null) {
                explicitCategory = normalizeGoalCategory(catSuffixMatcher.group(1))
            }
            working = working.substring(0, catSuffixMatcher.start()).trim()
        }

        // 2. Check for deadline / target date: e.g. "by Dec 31", "by Dec 31 2026", "before next month", "until Q4"
        var targetDate = ""
        val deadlinePattern = Pattern.compile("\\s+(?:by|before|until|deadline)\\s+([A-Za-z]+ \\d{1,2}(?:,?\\s+\\d{4})?|\\d{4}-\\d{2}-\\d{2}|[A-Za-z]+ \\d{4}|next month|end of year|end of the year|end of month|next year|summer|winter|spring|Q[1-4]|december|november|october|september|august|july|june|may|april|march|february|january)$", Pattern.CASE_INSENSITIVE)
        val deadlineMatcher = deadlinePattern.matcher(working)
        if (deadlineMatcher.find()) {
            targetDate = deadlineMatcher.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: ""
            working = working.substring(0, deadlineMatcher.start()).trim()
        }

        // 3. Extract quantity & metric unit
        var targetAmount = 0.0
        var metricUnit = ""
        var inferredCategory: String? = null

        val unitPattern = Pattern.compile("(\\d+(?:,\\d+)*(?:\\.\\d+)?)\\s*(₹|rs\\.?|inr|rupees?|dollars?|\\$|kms?|kilometers?|kgs?|kilograms?|books?|courses?|hours?|hrs?|projects?|milestones?|days?|workouts?|sessions?|steps|pages?)", Pattern.CASE_INSENSITIVE)
        val unitMatcher = unitPattern.matcher(working)
        if (unitMatcher.find()) {
            val numStr = unitMatcher.group(1)?.replace(",", "") ?: "0"
            targetAmount = numStr.toDoubleOrNull() ?: 0.0
            val rawUnit = unitMatcher.group(2)?.lowercase() ?: ""
            when {
                rawUnit in listOf("₹", "rs", "rs.", "inr", "rupee", "rupees", "$", "dollar", "dollars") -> {
                    metricUnit = if (rawUnit.startsWith("$")) "$" else "₹"
                    inferredCategory = "Financial"
                }
                rawUnit in listOf("km", "kms", "kilometer", "kilometers") -> {
                    metricUnit = "km"
                    inferredCategory = "Health & Fitness"
                }
                rawUnit in listOf("kg", "kgs", "kilogram", "kilograms") -> {
                    metricUnit = "kg"
                    inferredCategory = "Health & Fitness"
                }
                rawUnit in listOf("workout", "workouts") -> {
                    metricUnit = "workouts"
                    inferredCategory = "Health & Fitness"
                }
                rawUnit in listOf("step", "steps") -> {
                    metricUnit = "steps"
                    inferredCategory = "Health & Fitness"
                }
                rawUnit in listOf("book", "books") -> {
                    metricUnit = "books"
                    inferredCategory = "Education & Learning"
                }
                rawUnit in listOf("course", "courses") -> {
                    metricUnit = "courses"
                    inferredCategory = "Education & Learning"
                }
                rawUnit in listOf("hour", "hours", "hr", "hrs") -> {
                    metricUnit = "hours"
                    inferredCategory = "Education & Learning"
                }
                rawUnit in listOf("project", "projects", "milestone", "milestones") -> {
                    metricUnit = "projects"
                    inferredCategory = "Work & Career"
                }
                rawUnit in listOf("day", "days") -> {
                    metricUnit = "days"
                    inferredCategory = "Personal & Habits"
                }
                rawUnit in listOf("session", "sessions") -> {
                    metricUnit = "sessions"
                    inferredCategory = "Personal & Habits"
                }
                rawUnit in listOf("page", "pages") -> {
                    metricUnit = "pages"
                    inferredCategory = "Education & Learning"
                }
            }
        } else {
            val savePattern = Pattern.compile("save\\s+(\\d+(?:,\\d+)*(?:\\.\\d+)?)", Pattern.CASE_INSENSITIVE).matcher(working)
            if (savePattern.find()) {
                val numStr = savePattern.group(1)?.replace(",", "") ?: "0"
                targetAmount = numStr.toDoubleOrNull() ?: 0.0
                metricUnit = "₹"
                inferredCategory = "Financial"
            }
        }

        // 4. Resolve Category
        val resolvedCategory = explicitCategory ?: inferredCategory ?: inferCategoryFromKeywords(working)

        if (metricUnit.isBlank()) {
            metricUnit = when {
                resolvedCategory.contains("Financial", ignoreCase = true) -> "₹"
                resolvedCategory.contains("Health", ignoreCase = true) -> "km"
                resolvedCategory.contains("Work", ignoreCase = true) -> "projects"
                resolvedCategory.contains("Education", ignoreCase = true) -> "books"
                resolvedCategory.contains("Wellbeing", ignoreCase = true) -> "sessions"
                else -> "days"
            }
        }

        // 5. Clean Title
        var cleanTitle = working.trim()
        if (cleanTitle.startsWith("to ", ignoreCase = true)) {
            cleanTitle = cleanTitle.substring(3).trim()
        }
        cleanTitle = cleanTitle.replaceFirstChar { it.uppercase() }

        return ParsedGoal(
            title = cleanTitle,
            category = resolvedCategory,
            targetAmount = targetAmount,
            metricUnit = metricUnit,
            targetDate = targetDate
        )
    }

    private fun normalizeGoalCategory(raw: String?): String {
        return when (raw?.lowercase()?.trim()) {
            "health", "fitness", "health & fitness" -> "Health & Fitness"
            "education", "learning", "study", "education & learning" -> "Education & Learning"
            "work", "career", "business", "work & career" -> "Work & Career"
            "financial", "finance", "money" -> "Financial"
            "wellbeing", "lifestyle", "mindfulness", "wellbeing & lifestyle" -> "Wellbeing & Lifestyle"
            else -> "Personal & Habits"
        }
    }

    private fun inferCategoryFromKeywords(text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains("read") || lower.contains("study") || lower.contains("book") || lower.contains("course") || lower.contains("certif") || lower.contains("exam") || lower.contains("learn") -> "Education & Learning"
            lower.contains("run") || lower.contains("gym") || lower.contains("workout") || lower.contains("exercise") || lower.contains("weight") || lower.contains("walk") || lower.contains("cardio") -> "Health & Fitness"
            lower.contains("save") || lower.contains("invest") || lower.contains("debt") || lower.contains("budget") || lower.contains("rupee") || lower.contains("dollar") || lower.contains("money") -> "Financial"
            lower.contains("project") || lower.contains("client") || lower.contains("launch") || lower.contains("ship") || lower.contains("sales") || lower.contains("promote") || lower.contains("job") -> "Work & Career"
            lower.contains("meditat") || lower.contains("sleep") || lower.contains("water") || lower.contains("mindful") || lower.contains("yoga") -> "Wellbeing & Lifestyle"
            else -> "Personal & Habits"
        }
    }

    private fun extractCompleteMilestone(text: String): Pair<String, String>? {
        val patterns = listOf(
            "^(?:complete milestone|mark milestone|finish milestone)\\s+(.+?)(?:\\s+(?:done|completed|as completed|as done))?\\s+(?:in|for|on)\\s+(?:project\\s+)?(.+)$",
            "^(?:mark|check off)\\s+(?:milestone\\s+)?(.+?)\\s+(?:as\\s+)?(?:completed|done)\\s+(?:in|for|on)\\s+(?:project\\s+)?(.+)$"
        )
        for (pat in patterns) {
            val m = Pattern.compile(pat, Pattern.CASE_INSENSITIVE).matcher(text.trim())
            if (m.find()) {
                val milestone = m.group(1)?.trim() ?: continue
                val project = m.group(2)?.trim() ?: continue
                return Pair(milestone, project)
            }
        }
        return null
    }

    private fun extractAddMilestone(text: String): Pair<String, String>? {
        val patterns = listOf(
            "^(?:add milestone|create milestone|new milestone)\\s+(.+?)\\s+(?:to|for|in)\\s+(?:project\\s+)?(.+)$"
        )
        for (pat in patterns) {
            val m = Pattern.compile(pat, Pattern.CASE_INSENSITIVE).matcher(text.trim())
            if (m.find()) {
                val milestone = m.group(1)?.trim() ?: continue
                val project = m.group(2)?.trim() ?: continue
                return Pair(milestone, project)
            }
        }
        return null
    }

    private fun extractProjectDeadlineUpdate(text: String): Pair<String, String>? {
        val patterns = listOf(
            "^(?:in\\s+|for\\s+)?project\\s+(.+?)\\s+(?:add|at|set|update|put|change)\\s+(?:a\\s+|the\\s+)?deadline\\s+(?:of|to|for|as|is)\\s+(.+)$",
            "^(?:update|change|set)\\s+(?:the\\s+)?deadline\\s+(?:of|for)\\s+(?:project\\s+)?(.+?)\\s+(?:to|as|for)\\s+(.+)$",
            "^(?:set deadline (?:for|of) project|change deadline (?:for|of) project|update deadline (?:for|of) project|set project)\\s+(.+?)\\s+(?:deadline to|to deadline|to|as)\\s+(.+)$",
            "^(?:project\\s+)?(.+?)\\s+deadline\\s+is\\s+(.+)$"
        )
        for (pat in patterns) {
            val m = Pattern.compile(pat, Pattern.CASE_INSENSITIVE).matcher(text.trim())
            if (m.find()) {
                val project = m.group(1)?.trim() ?: continue
                val deadline = m.group(2)?.trim() ?: continue
                if (project.isNotBlank() && deadline.isNotBlank()) {
                    return Pair(project, deadline)
                }
            }
        }
        return null
    }

    private fun extractProject(text: String): ProjectVoiceMatch? {
        val clean = text.trim()
        val prefixes = listOf(
            "create a project called", "create a new project", "create new project",
            "create a project for", "create a project", "create project",
            "start a project", "start project", "new project", "plan project"
        )
        val prefix = prefixes.firstOrNull { clean.startsWith(it, ignoreCase = true) } ?: return null
        var remainder = clean.substring(prefix.length).trim().removePrefix(":").trim()
        if (remainder.isBlank()) return null

        var deadline = ""
        var milestones = emptyList<String>()

        // Check for milestones
        val milestoneSplit = Pattern.compile("\\s+(?:with|and)?\\s*milestones?:?\\s*", Pattern.CASE_INSENSITIVE).split(remainder)
        if (milestoneSplit.size > 1) {
            remainder = milestoneSplit[0].trim()
            milestones = milestoneSplit[1].split(Regex("[,;]|\\band\\b")).map { it.trim() }.filter { it.isNotBlank() }
        }

        // Check for deadline
        val deadlineMatch = Pattern.compile("\\s+(?:with deadline|due|deadline)\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(remainder)
        if (deadlineMatch.find()) {
            deadline = deadlineMatch.group(1)?.trim() ?: ""
            remainder = remainder.substring(0, deadlineMatch.start()).trim()
        }

        val name = remainder.trim()
        if (name.isBlank()) return null
        return ProjectVoiceMatch(name = name, deadline = deadline, milestones = milestones)
    }

    private fun extractTaskCreation(text: String): Pair<String, Priority>? {
        var priority = Priority.NORMAL
        val lower = text.lowercase()
        if (lower.contains("urgent") || lower.contains("critical") || lower.contains("紧急") || lower.contains("срочно")) priority = Priority.CRITICAL
        else if (lower.contains("important") || lower.contains("high priority") || lower.contains("重要") || lower.contains("важно")) priority = Priority.HIGH
        else if (lower.contains("low priority")) priority = Priority.LOW

        val patterns = listOf(
            "^(?:create|add|ad|crate|new|make)\\s+(?:a\\s+|an\\s+|new\\s+)?(?:(?:high|urgent|critical|low|normal|important)\\s+(?:priority\\s+)?)?(?:task|to-?do|todo)(?:\\s+(?:about|for|to|on|regarding|called|named|titled|:))?\\s+(.+?)(?:\\s+to my tasks)?$",
            "^(?:task:?|add)\\s+(.+?)(?:\\s+to my tasks)?$",
            "^(?:remind me to|i need to|i have to|todo:?)\\s+(.+)$",
            // Chinese patterns
            "^(?:新建任务|添加任务|记下任务|创建任务|新任务|任务)\\s*[:：]?\\s*(.+)$",
            // Russian patterns
            "^(?:добавь задачу|добавить задачу|новая задача|создай задачу|задача)\\s*[:]?\\s*(.+)$",
            // Hindi / Hinglish patterns
            "^(?:naya task|task likho|task banao)\\s*[:]?\\s*(.+)$",
            "^(.+?)\\s*(?:ka task banao|ka task likho|likho|yaad dilana)$"
        )

        for (pat in patterns) {
            val m = Pattern.compile(pat, Pattern.CASE_INSENSITIVE).matcher(text.trim())
            if (m.find()) {
                var title = m.group(1)?.trim() ?: continue
                title = title.replace(Regex("(?i)\\b(urgent|critical|important|high priority|low priority)\\b"), "").trim()
                if (title.isNotEmpty()) {
                    return Pair(title.replaceFirstChar { it.uppercase() }, priority)
                }
            }
        }
        return null
    }

    // -------------------------------------------------------------
    // Additional Segment Extractors (Segments 7, 8, 9, 10, 11, 12, 13, 15)
    // -------------------------------------------------------------

    fun extractScheduleBlock(text: String): ScheduleBlockMatch? {
        val trimmed = text.trim()
        val p1 = Pattern.compile("^(?:schedule|book|block)\\s+(.+?)\\s+(?:from\\s+)?(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?)\\s+(?:to|-|until)\\s+(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?)$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p1.find()) {
            val title = p1.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Schedule Block"
            val start = p1.group(2)?.trim()?.uppercase() ?: "09:00 AM"
            val end = p1.group(3)?.trim()?.uppercase() ?: "10:00 AM"
            val category = inferScheduleCategory(title)
            return ScheduleBlockMatch(title = title, startTime = start, endTime = end, category = category)
        }
        val p2 = Pattern.compile("^(?:block|schedule)\\s+(?:from\\s+)?(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?)\\s+(?:to|-|until)\\s+(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?)\\s+(?:for|on)\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p2.find()) {
            val start = p2.group(1)?.trim()?.uppercase() ?: "09:00 AM"
            val end = p2.group(2)?.trim()?.uppercase() ?: "10:00 AM"
            val title = p2.group(3)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Deep Work"
            val category = inferScheduleCategory(title)
            return ScheduleBlockMatch(title = title, startTime = start, endTime = end, category = category)
        }
        return null
    }

    private fun inferScheduleCategory(title: String): String {
        val lower = title.lowercase()
        return when {
            lower.contains("meeting") || lower.contains("call") || lower.contains("sync") -> "Meeting"
            lower.contains("workout") || lower.contains("gym") || lower.contains("run") -> "Health"
            lower.contains("study") || lower.contains("read") || lower.contains("learning") -> "Learning"
            else -> "Deep Work"
        }
    }

    fun extractPerson(text: String): PersonMatch? {
        val trimmed = text.trim()
        val p = Pattern.compile("^(?:add|save|create)\\s+(?:contact|person|friend)\\s+([^,]+?)(?:\\s+(?:(?:as|relation)\\s+)?(friend|colleague|family|doctor|client|mentor|partner))?(?:\\s+(?:with phone|phone|mobile)\\s+(\\d+))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            val name = p.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: return null
            val rel = p.group(2)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Friend"
            val phone = p.group(3)?.trim() ?: ""
            return PersonMatch(name = name, relationType = rel, phone = phone)
        }
        return null
    }

    fun extractInteraction(text: String): Triple<String, String, String>? {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()
        val p = Pattern.compile("^(?:talked to|spoke with|met with|called|had a call with|logged meeting with)\\s+([^,]+?)(?:\\s+(?:about|regarding|for|discussed)\\s+(.+))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            val person = p.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: return null
            val topic = p.group(2)?.trim() ?: "Conversation"
            val type = if (lower.contains("call") || lower.contains("called")) "Call" else "Meeting"
            return Triple(person, topic, type)
        }
        return null
    }

    fun extractHydration(text: String): HydrationMatch? {
        val trimmed = text.trim()
        val vesselPattern = Pattern.compile(
            "^(?:i\\s+)?(?:just\\s+)?(?:drank|log|logged|drink|took|take|had)\\s+(?:(\\d+|a|an)\\s+)?(cup|cups|glass|glasses|mug|mugs|bottle|bottles)\\s*(?:of\\s+)?(?:water)?$",
            Pattern.CASE_INSENSITIVE
        ).matcher(trimmed)
        if (vesselPattern.find()) {
            val rawCount = vesselPattern.group(1)?.lowercase()
            val count = when (rawCount) {
                null, "", "a", "an" -> 1
                else -> rawCount.toIntOrNull() ?: 1
            }
            val unit = vesselPattern.group(2)?.lowercase() ?: "glass"
            val perUnitMl = if (unit.startsWith("bottle")) 500 else 250
            return HydrationMatch(amountMl = count * perUnitMl)
        }
        val literPattern = Pattern.compile(
            "^(?:i\\s+)?(?:just\\s+)?(?:drank|log|logged|drink|took|take|had)\\s+(\\d+(?:\\.\\d+)?)\\s*(?:liter|liters|l)\\s*(?:of\\s+)?water$",
            Pattern.CASE_INSENSITIVE
        ).matcher(trimmed)
        if (literPattern.find()) {
            val liters = literPattern.group(1)?.toDoubleOrNull() ?: 1.0
            return HydrationMatch(amountMl = (liters * 1000).toInt())
        }
        val mlPattern = Pattern.compile(
            "^(?:i\\s+)?(?:just\\s+)?(?:drank|log|logged|drink|took|take|had)\\s+(\\d+)\\s*(?:ml|milliliters?)\\s*(?:of\\s+)?water$",
            Pattern.CASE_INSENSITIVE
        ).matcher(trimmed)
        if (mlPattern.find()) {
            val ml = mlPattern.group(1)?.toIntOrNull() ?: 250
            return HydrationMatch(amountMl = ml)
        }
        return null
    }

    fun extractSleep(text: String): SleepMatch? {
        val trimmed = text.trim()
        val p1 = Pattern.compile("^(?:log|logged)\\s+sleep\\s+(?:from\\s+)?(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?)\\s+(?:to|-)\\s+(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?)(?:\\s+(restful|deep|disturbed|light))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p1.find()) {
            val bed = p1.group(1)?.trim()?.uppercase() ?: "11:00 PM"
            val wake = p1.group(2)?.trim()?.uppercase() ?: "07:00 AM"
            val quality = p1.group(3)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Restful"
            return SleepMatch(bedtime = bed, waketime = wake, durationText = "7h 30m", qualityRating = 4, qualityLabel = quality)
        }
        val p2 = Pattern.compile("^(?:slept|log sleep)\\s+(\\d+(?:\\.\\d+)?)\\s*hours?(?:\\s+(restful|deep|disturbed|light))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p2.find()) {
            val hrs = p2.group(1)?.trim() ?: "7"
            val quality = p2.group(2)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Restful"
            return SleepMatch(bedtime = "11:00 PM", waketime = "07:00 AM", durationText = "${hrs}h", qualityRating = 4, qualityLabel = quality)
        }
        return null
    }

    fun extractMood(text: String): MoodMatch? {
        val trimmed = text.trim()
        val p = Pattern.compile("^(?:log|logged|record)\\s+mood\\s+([^,]+?)(?:\\s+energy\\s+(high|medium|low))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            val mood = p.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Good"
            val energy = p.group(2)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Medium"
            return MoodMatch(mood = mood, energyLevel = energy)
        }
        val pFeeling = Pattern.compile("^(?:feeling|i am feeling|i'm feeling)\\s+(great|tired|happy|sad|stressed|calm|exhausted|awesome|energetic|energized|anxious|motivated|focused|good|low)(?:\\b.*)?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (pFeeling.find()) {
            val mood = pFeeling.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Reflective"
            val energy = if (mood in listOf("Tired", "Exhausted", "Sad", "Low")) "Low" else "High"
            return MoodMatch(mood = mood, energyLevel = energy, note = trimmed)
        }
        return null
    }

    fun extractCompleteHabit(text: String): String? {
        val trimmed = text.trim()
        val p = Pattern.compile("^(?:complete|completed|finish|finished|mark)\\s+habit\\s+([^,]+?)(?:\\s+(?:as\\s+)?(?:done|complete|finished))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            return p.group(1)?.trim()?.replaceFirstChar { it.uppercase() }
        }
        return null
    }

    fun extractHabit(text: String): HabitMatch? {
        val trimmed = text.trim()
        val p = Pattern.compile("^(?:create|start|add)\\s+habit\\s+([^,]+?)(?:\\s+(daily|weekly))?(?:\\s+at\\s+(\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?))?$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            val name = p.group(1)?.trim()?.replaceFirstChar { it.uppercase() } ?: return null
            val freq = p.group(2)?.trim()?.replaceFirstChar { it.uppercase() } ?: "Daily"
            val time = p.group(3)?.trim()?.uppercase() ?: "08:00 AM"
            return HabitMatch(name = name, frequency = freq, reminderTime = time)
        }
        return null
    }

    fun extractKnowledgeVault(text: String): KnowledgeMatch? {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()

        // Explicit durable personal facts ("my work shift is...", "my preference is...", "i prefer...")
        val personalFactPattern = Pattern.compile(
            "^(?:remember(?:\\s+that)?\\s+(?:i\\s+|my\\s+)|keep\\s+in\\s+mind(?:\\s+that)?\\s+|" +
                "(?:my\\s+(?:work\\s+shift|shift|schedule|routine|preference|preferences|diet|allergy|allergies|" +
                "sleep\\s+target|focus\\s+hours?|office|timezone|role|job|name|birthday)\\s+(?:is|are))|" +
                "(?:i\\s+(?:prefer|always|never|work\\s+from|sleep\\s+at|wake\\s+up\\s+at)\\s+))(.+)$",
            Pattern.CASE_INSENSITIVE
        )
        if (personalFactPattern.matcher(trimmed).find()) {
            val cleanedFact = trimmed
                .replace(Regex("^(?:remember(?:\\s+that)?|keep\\s+in\\s+mind(?:\\s+that)?)\\s+", RegexOption.IGNORE_CASE), "")
                .trim()
                .replaceFirstChar { it.uppercase() }
            if (cleanedFact.isNotBlank()) {
                val category = when {
                    lower.contains("shift") || lower.contains("work") || lower.contains("focus") || lower.contains("schedule") -> "Work & Schedule"
                    lower.contains("prefer") || lower.contains("diet") || lower.contains("allergy") -> "Preferences"
                    else -> "Core Identity"
                }
                val title = if (cleanedFact.length > 36) cleanedFact.take(36).trim() + "..." else cleanedFact
                return KnowledgeMatch(title = title, content = cleanedFact, category = category, isCoreMemory = true)
            }
        }

        val p = Pattern.compile("^(?:remember that|save note|store note|save memory|vault remember)\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            val content = p.group(1)?.trim() ?: return null
            val title = if (content.length > 30) content.take(30).trim() + "..." else content
            val isCore = content.lowercase().let { it.startsWith("i ") || it.startsWith("my ") }
            return KnowledgeMatch(title = title, content = content, isCoreMemory = isCore)
        }
        return null
    }

    fun extractIntakeCapture(text: String): CaptureMatch? {
        val trimmed = text.trim()
        val p = Pattern.compile("^(?:capture note|quick capture|intake note|capture idea|capture thought|raw capture)\\s+(?:about\\s+)?(.+)$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            val note = p.group(1)?.trim() ?: return null
            return CaptureMatch(noteText = note)
        }
        return null
    }

    fun extractAttentionAcknowledge(text: String): Long? {
        val trimmed = text.trim()
        val p = Pattern.compile("^(?:acknowledge|dismiss|clear)\\s+alert\\s+#?(\\d+)$", Pattern.CASE_INSENSITIVE).matcher(trimmed)
        if (p.find()) {
            return p.group(1)?.toLongOrNull()
        }
        return null
    }

    fun extractAttentionCreate(text: String): Pair<String, String>? {
        val trimmed = text.trim()
        val p = Pattern.compile(
            "^(?:add|create|log|raise|flag)\\s+(?:an?\\s+|new\\s+)?(?:(critical|urgent|high|important|normal|low|info)\\s+)?(?:attention\\s+|priority\\s+)?(?:alert|attention(?:\\s+event)?|notification)(?:\\s+(?:about|for|regarding|titled|:))?\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(trimmed)
        if (p.find()) {
            val rawUrgency = p.group(1)?.lowercase()?.trim()
            val title = p.group(2)?.trim()?.replaceFirstChar { it.uppercase() } ?: return null
            if (title.isBlank()) return null
            val urgency = when (rawUrgency) {
                "critical" -> "Critical"
                "urgent", "high", "important" -> "High"
                "low", "info" -> "Info"
                else -> "Normal"
            }
            return title to urgency
        }
        return null
    }

    fun extractSystemRule(text: String): RuleMatch? {
        val trimmed = text.trim()
        val p = Pattern.compile(
            "^(?:add|create|set)\\s+(?:an?\\s+|new\\s+)?(?:(strict|hard|warn|soft)\\s+)?(?:(?:safety|system)\\s+)?rule\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(trimmed)
        if (p.find()) {
            val rawLevel = p.group(1)?.lowercase()?.trim()
            val rule = p.group(2)?.trim() ?: return null
            if (rule.isBlank()) return null
            val level = when (rawLevel) {
                "warn", "soft" -> "Warn"
                else -> "Strict"
            }
            return RuleMatch(ruleText = rule, enforcementLevel = level)
        }
        return null
    }

    // -------------------------------------------------------------
    // Uniform 16-Segment Matrix Parsers (COUNT / UPDATE / DELETE)
    // -------------------------------------------------------------

    private fun extractMatrixCount(text: String, lower: String): ParsedIntent? {
        val countRegex = Pattern.compile("^(?:how many|count(?: all| the| my)?|total(?: number of)?|number of)\\s+(.+)$", Pattern.CASE_INSENSITIVE)
        val m = countRegex.matcher(text.trim())
        if (!m.find()) return null
        val rest = m.group(1)?.trim() ?: return null
        val target = DexterCapabilityMatrix.resolveTargetFromText(rest)
            ?: DexterCapabilityMatrix.resolveTarget(
                DexterCapabilityMatrix.findCandidateSegments(rest, maxCount = 1).firstOrNull()?.segmentId ?: return null,
                null,
                rest
            ) ?: return null
        val restLower = rest.lowercase()
        val filter = when {
            restLower.contains("pending") || restLower.contains("open") || restLower.contains("active") || restLower.contains("unprocessed") -> "PENDING"
            restLower.contains("completed") || restLower.contains("done") || restLower.contains("finished") || restLower.contains("processed") -> "COMPLETED"
            else -> "ALL"
        }
        val params = mutableMapOf<String, Any?>(
            "segment" to target.segment.segmentId,
            "filter_status" to filter
        )
        target.subTable?.let { params["table"] = it.tableName }
        return ParsedIntent(intent = "MATRIX_COUNT", parameters = params)
    }

    private fun extractMatrixUpdate(text: String, lower: String): ParsedIntent? {
        // 1. Update priority/status/enforcement/enabled: e.g. "make reading book high priority", "mark goal marathon completed"
        val attrPattern = Pattern.compile(
            "^(?:make|set|change|update|edit|mark)\\s+(?:the\\s+|my\\s+)?(.+?)\\s+(?:priority\\s+(?:to|as)\\s+|status\\s+(?:to|as)\\s+|to\\s+|as\\s+)?(critical|asap|high\\s+priority|urgent\\s+priority|urgent|high|normal\\s+priority|normal|medium|low\\s+priority|low|someday|completed|complete|done|pending|enabled|disabled|strict|warn)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(text.trim())
        if (attrPattern.find()) {
            val rawTarget = attrPattern.group(1)?.trim() ?: ""
            val rawVal = attrPattern.group(2)?.lowercase()?.trim() ?: ""
            if (rawTarget.isBlank() || rawTarget.equals("all", true) || rawTarget.contains("all pending tasks") || rawTarget.contains("all tasks")) {
                return null
            }
            // Leave "mark <task> done/complete/completed" on Segment 1 when user didn't specify a non-task segment unless status is pending/priority
            val target = resolveMatrixTargetOrDefaultTask(lower)
            val seg = target.segment
            val cleanVal = rawVal.removeSuffix(" priority").trim()
            val fieldKey = when {
                seg.segmentId == 13 && cleanVal in setOf("critical", "high", "urgent", "normal") -> "urgency"
                seg.segmentId == 15 && cleanVal in setOf("strict", "warn") -> "enforcement_level"
                cleanVal in setOf("critical", "asap", "urgent", "high", "normal", "medium", "low", "someday") && target.priorityColumn != null -> target.priorityColumn
                cleanVal in setOf("enabled", "disabled") && target.statusColumn != null -> target.statusColumn
                else -> target.statusColumn ?: target.priorityColumn ?: "status"
            }
            val normalized = DexterCapabilityMatrix.normalizeFieldValue(seg.segmentId, fieldKey, cleanVal, target.tableName)
            val fields = if (normalized != null) mapOf(normalized.first to normalized.second) else mapOf(fieldKey to cleanVal.uppercase())
            val params = mutableMapOf<String, Any?>(
                "segment" to seg.segmentId,
                "target_query" to rawTarget,
                "fields" to fields
            )
            target.subTable?.let { params["table"] = it.tableName }
            return ParsedIntent(intent = "MATRIX_UPDATE", parameters = params)
        }

        // 2. Rename / edit display field: "rename task X to Y", "rename note chapter two to chapter three"
        val renamePattern = Pattern.compile(
            "^(?:rename|change\\s+(?:title|name|label)\\s+of|edit\\s+(?:title|name|label)\\s+of)\\s+(?:the\\s+|my\\s+)?(?:task|goal|project|milestone|habit|alarm|reminder|note|contact|schedule\\s+block|expense)?\\s*(.+?)\\s+to\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(text.trim())
        if (renamePattern.find()) {
            val targetName = renamePattern.group(1)?.trim() ?: ""
            val newName = renamePattern.group(2)?.trim() ?: ""
            if (targetName.isNotBlank() && newName.isNotBlank()) {
                val target = resolveMatrixTargetOrDefaultTask(lower)
                val params = mutableMapOf<String, Any?>(
                    "segment" to target.segment.segmentId,
                    "target_query" to targetName,
                    "fields" to mapOf(target.displayColumn to newName.replaceFirstChar { it.uppercase() })
                )
                target.subTable?.let { params["table"] = it.tableName }
                return ParsedIntent(intent = "MATRIX_UPDATE", parameters = params)
            }
        }

        // 3. Disable/enable specific alarm/habit/rule by name
        val togglePattern = Pattern.compile(
            "^(enable|disable|turn on|turn off)\\s+(?:the\\s+|my\\s+)?(?:alarm|reminder|habit|rule)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE
        ).matcher(text.trim())
        if (togglePattern.find()) {
            val verb = togglePattern.group(1)?.lowercase()?.trim() ?: ""
            val targetName = togglePattern.group(2)?.trim() ?: ""
            if (targetName.isNotBlank() && !targetName.equals("all", true)) {
                val target = resolveMatrixTargetOrDefaultTask(lower)
                val statusCol = target.statusColumn ?: "is_enabled"
                val enabledVal = if (verb == "enable" || verb == "turn on") 1 else 0
                val params = mutableMapOf<String, Any?>(
                    "segment" to target.segment.segmentId,
                    "target_query" to targetName,
                    "fields" to mapOf(statusCol to enabledVal)
                )
                target.subTable?.let { params["table"] = it.tableName }
                return ParsedIntent(intent = "MATRIX_UPDATE", parameters = params)
            }
        }
        return null
    }

    private fun extractMatrixDelete(text: String, lower: String): ParsedIntent? {
        val delMatch = Pattern.compile("^(?:delete|remove|cancel)\\s+(?:the\\s+|my\\s+)?(.+)$", Pattern.CASE_INSENSITIVE).matcher(text.trim())
        if (!delMatch.find()) return null
        val remainder = delMatch.group(1)?.trim() ?: return null
        val resolved = DexterCapabilityMatrix.resolveTargetFromText(lower) ?: return null
        // Primary Segment 1 tasks continue through CANCEL_TASK_TITLE
        if (resolved.segment.segmentId == 1 && resolved.subTable == null) return null

        val isBulk = lower.contains(" all ")
        if (resolved.segment.segmentId == 6 && isBulk) return null // Existing CANCEL_ALARMS bulk flow handles this
        if (SegmentOp.DELETE !in resolved.segment.supportedOps) return null

        val params = mutableMapOf<String, Any?>(
            "segment" to resolved.segment.segmentId,
            "target_query" to remainder,
            "is_bulk" to isBulk
        )
        resolved.subTable?.let { params["table"] = it.tableName }
        return ParsedIntent(
            intent = "MATRIX_DELETE",
            parameters = params,
            requiresConfirmation = isBulk,
            confirmationPrompt = if (isBulk) "Delete all matching records in ${resolved.segment.segmentTitle}? Confirm?" else null
        )
    }

    private fun resolveMatrixTargetOrDefaultTask(lower: String): ResolvedMatrixTarget {
        return DexterCapabilityMatrix.resolveTargetFromText(lower)
            ?: DexterCapabilityMatrix.resolveTarget(1)!!
    }
}
