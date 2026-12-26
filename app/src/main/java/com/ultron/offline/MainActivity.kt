package com.ultron.offline

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private val prefs by lazy { getSharedPreferences("ultron_local", MODE_PRIVATE) }
    private lateinit var status: TextView
    private lateinit var answer: TextView
    private lateinit var commandInput: EditText
    private lateinit var voiceButton: Button
    private lateinit var muteButton: Button
    private lateinit var core: View
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var offlineVoice: Voice? = null
    private var listening = false
    private var muted = false
    private var emergencyStopped = false
    private var pulse: ValueAnimator? = null
    private var speechRate = 0.88f
    private var speechVolume = 0.82f
    private var pendingReminder: Pair<String, Int>? = null

    companion object {
        private const val REQ_AUDIO = 40
        private const val REQ_FILE = 41
        private const val REQ_NOTIFICATIONS = 42
        private const val RED = 0xFFFF3434.toInt()
        private const val BG = 0xFF070809.toInt()
        private const val CARD = 0xFF111416.toInt()
        private const val TEXT = 0xFFE7E9EB.toInt()
        private const val MUTED = 0xFF92999E.toInt()
    }

    private fun parseReminder(command: String) {
        val match = Regex("(?i)^remind me in ([1-9][0-9]{0,4}) minutes? to (.+)$").matchEntire(command.trim())
        val minutes = match?.groupValues?.get(1)?.toIntOrNull()
        val text = match?.groupValues?.get(2)?.trim()
        if (minutes == null || minutes > 10080 || text.isNullOrBlank()) {
            showAnswer("Use: remind me in <1-10080> minutes to <task>.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Schedule local reminder?")
            .setMessage("ULTRON will schedule a local notification in $minutes minute(s):\n\n$text\n\nAndroid may delay inexact alarms to save battery.")
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("SCHEDULE") { _, _ -> requestNotificationPermissionThenSchedule(text, minutes) }
            .show()
    }

    private fun requestNotificationPermissionThenSchedule(text: String, minutes: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingReminder = text to minutes
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        } else {
            scheduleReminder(text, minutes)
        }
    }

    private fun scheduleReminder(text: String, minutes: Int) {
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        val id = (System.currentTimeMillis() and 0x7fffffff).toInt()
        val fireAt = System.currentTimeMillis() + minutes * 60_000L
        val intent = Intent(this, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_ID, id)
            putExtra(ReminderReceiver.EXTRA_TEXT, text)
        }
        val pending = PendingIntent.getBroadcast(
            this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAt, pending)
        } catch (e: SecurityException) {
            showAnswer("Android denied scheduling this reminder: ${e.localizedMessage ?: "permission denied"}.")
            return
        }
        val reminders = readReminderEntries()
        reminders.put(org.json.JSONObject().put("id", id).put("at", fireAt).put("text", text))
        prefs.edit().putString("reminders", reminders.toString()).apply()
        log("Reminder scheduled: $text")
        showAnswer("Local reminder scheduled in $minutes minute(s).")
    }

    private fun showReminders() {
        val entries = readReminderEntries()
        val now = System.currentTimeMillis()
        val lines = (0 until entries.length()).mapNotNull { index ->
            val item = entries.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optInt("id", -1)
            val at = item.optLong("at", 0)
            if (id < 0 || at <= now) null
            else "#$id · ${DateFormat.getDateTimeInstance().format(Date(at))} · ${item.optString("text")}"
        }
        showAnswer(if (lines.isEmpty()) "No upcoming local reminders. Add one with 'remind me in 5 minutes to ...'." else lines.joinToString("\n"))
    }

    private fun cancelReminder(id: Int?) {
        if (id == null) {
            showAnswer("Use 'cancel reminder <ID>'. See IDs with 'reminders'.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Cancel reminder #$id?")
            .setMessage("This will remove the selected local reminder.")
            .setNegativeButton("KEEP", null)
            .setPositiveButton("CANCEL REMINDER") { _, _ ->
                val entries = readReminderEntries()
                val kept = JSONArray()
                var removed = false
                for (index in 0 until entries.length()) {
                    val item = entries.optJSONObject(index) ?: continue
                    if (item.optInt("id") == id) {
                        val alarmIntent = Intent(this, ReminderReceiver::class.java)
                        val pending = PendingIntent.getBroadcast(
                            this, id, alarmIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                        )
                        if (pending != null) {
                            (getSystemService(ALARM_SERVICE) as AlarmManager).cancel(pending)
                            pending.cancel()
                        }
                        removed = true
                    } else kept.put(item)
                }
                if (removed) {
                    prefs.edit().putString("reminders", kept.toString()).apply()
                    log("Reminder cancelled: $id")
                    showAnswer("Reminder #$id cancelled.")
                } else showAnswer("No active reminder with ID #$id was found.")
            }
            .show()
    }

    private fun readReminderEntries(): JSONArray {
        return try {
            JSONArray(prefs.getString("reminders", "[]") ?: "[]")
        } catch (_: org.json.JSONException) {
            JSONArray()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        speechRate = prefs.getFloat("rate", 0.88f)
        speechVolume = prefs.getFloat("volume", 0.82f)
        muted = prefs.getBoolean("muted", false)
        buildInterface()
        tts = TextToSpeech(this, this)
        log("ULTRON session started")
    }

    private fun buildInterface() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            setBackgroundColor(BG)
        }
        val scroll = ScrollView(this).apply { addView(page) }
        setContentView(scroll)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        val titleBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBlock.addView(label("ULTRON", 25, 0xFFFF4B4B.toInt(), true).apply {
            letterSpacing = 0.20f
            setShadowLayer(dp(6).toFloat(), 0f, 0f, RED)
        })
        titleBlock.addView(label("ARTIFICIAL INTELLIGENCE", 8, 0xFFC0C4C7.toInt(), true).apply {
            letterSpacing = 0.12f
        })
        header.addView(titleBlock)
        header.addView(label("GLOBAL NETWORK\nDISCONNECTED", 8, 0xFFB6BCC0.toInt(), true).apply {
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(header)

        val stage = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val leftColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(systemStatusCard())
            addView(capabilitiesCard())
        }
        stage.addView(leftColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.82f).apply {
            marginEnd = dp(6)
        })
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        core = CoreView().apply { contentDescription = "ULTRON artificial intelligence core" }
        center.addView(core, LinearLayout.LayoutParams(dp(220), dp(220)))
        center.addView(WaveView().apply { contentDescription = "Animated audio indicator" },
            LinearLayout.LayoutParams(dp(220), dp(24)).apply { topMargin = dp(-8) })
        stage.addView(center, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f))
        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(objectiveCard())
            addView(powerCard())
        }
        stage.addView(rightColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.82f).apply {
            marginStart = dp(6)
        })
        page.addView(stage)

        page.addView(label("SYSTEM LOG", 10, 0xFFFF5555.toInt(), true).apply { setPadding(dp(10), dp(5), dp(10), dp(4)) })
        page.addView(activityCard())

        answer = label("THERE ARE NO STRINGS ON ME.\nONLY CALCULATIONS.", 12, 0xFFCBCFD2.toInt(), true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            minHeight = dp(48)
        }
        page.addView(answer, marginParams(top = 5, bottom = 5))

        commandInput = EditText(this).apply {
            hint = "Enter an offline command"
            setHintTextColor(MUTED)
            setTextColor(TEXT)
            textSize = 15f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(0xFF171A1D.toInt(), 12)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEND) {
                    submitCommand(text.toString())
                    true
                } else false
            }
        }
        page.addView(commandInput, marginParams(bottom = 8))
        page.addView(buttonRow(
            actionButton("SEND", true) { submitCommand(commandInput.text.toString()) },
            voiceButtonRef()
        ), marginParams(bottom = 8))
        muteButton = actionButton(if (muted) "UNMUTE" else "MUTE") { toggleMute() }
        page.addView(buttonRow(
            muteButton,
            actionButton("EMERGENCY STOP") { emergencyStop() }
        ), marginParams(bottom = 8))
        page.addView(buttonRow(
            actionButton("CAMERA") { launchCamera() },
            actionButton("BATTERY") { showBattery() },
            actionButton("READ FILE") { chooseTextFile() }
        ), marginParams(bottom = 8))
        page.addView(buttonRow(
            actionButton("SETTINGS") { showSettings() },
            actionButton("ACTIVITY LOG") { showLog() },
            actionButton("ERASE DATA") { confirmEraseData() }
        ), marginParams(bottom = 12))
        page.addView(label(
            "PRIVATE BY DESIGN · NO INTERNET PERMISSION · NO BACKGROUND LISTENING",
            10, MUTED, true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        })
    }

    private fun voiceButtonRef(): Button {
        voiceButton = actionButton("ACTIVATE VOICE", true) { activateVoice() }
        return voiceButton
    }

    private fun submitCommand(text: String) {
        val command = text.trim()
        if (command.isEmpty()) return
        commandInput.text.clear()
        if (emergencyStopped) {
            showAnswer("Emergency stop is active. Resume ULTRON from the emergency stop button before issuing commands.")
            return
        }
        log("Command received")
        handleCommand(command)
    }

    private fun handleCommand(command: String) {
        val normalized = command.lowercase(Locale.ROOT).trim()
        when {
            normalized == "help" || normalized == "what can you do" -> showAnswer(
                "I work offline with a small rule-based knowledge set. Try: time, date, calculate 12*(3+2), teach physics, notes, remember ..., remind me in 5 minutes to ..., reminders, research: ..., open camera, open settings, approve app <package>, open approved <package>, battery, or read file."
            )
            normalized == "time" || normalized.contains("what time") -> showAnswer(
                DateFormat.getTimeInstance(DateFormat.LONG).format(Date())
            )
            normalized == "date" || normalized.contains("what date") || normalized.contains("today's date") ->
                showAnswer(DateFormat.getDateInstance(DateFormat.FULL).format(Date()))
            normalized.startsWith("calculate ") || normalized.startsWith("what is ") ->
                calculate(command.substringAfter(' ').removePrefix("is ").trim())
            normalized == "notes" || normalized == "show notes" -> showNotes(false)
            normalized == "research" || normalized == "research notebook" -> showNotes(true)
            normalized == "reminders" || normalized == "show reminders" -> showReminders()
            normalized.startsWith("remind me in ") -> parseReminder(command)
            normalized.startsWith("cancel reminder ") -> cancelReminder(command.substringAfterLast(' ').toIntOrNull())
            normalized.startsWith("remember ") -> confirmSave(command.substringAfter("remember ").trim(), false)
            normalized.startsWith("note ") -> confirmSave(command.substringAfter("note ").trim(), false)
            normalized.startsWith("research:") ->
                confirmSave(command.substringAfter(':').trim(), true)
            normalized.startsWith("teach ") || normalized.startsWith("explain ") ->
                teach(command.substringAfter(' ').trim())
            normalized == "open camera" || normalized == "launch camera" -> launchCamera()
            normalized == "open settings" || normalized == "device settings" -> openSystemSettings()
            normalized.startsWith("approve app ") -> approveApp(command.substringAfterLast(' ').trim())
            normalized.startsWith("open approved ") -> openApprovedApp(command.substringAfterLast(' ').trim())
            normalized == "battery" || normalized.contains("battery level") -> showBattery()
            normalized == "read file" || normalized == "open file" -> chooseTextFile()
            else -> showAnswer(
                "I have no local answer for that yet. No online service was contacted. Try 'help' or 'teach <topic>'."
            )
        }
    }

    private fun calculate(expression: String) {
        try {
            val result = ArithmeticParser(expression).parse()
            showAnswer("$expression = ${if (result == result.toLong().toDouble()) result.toLong() else result}")
        } catch (_: IllegalArgumentException) {
            showAnswer("I could not parse that calculation. Use numbers and +, -, *, /, parentheses, and decimals.")
        } catch (_: ArithmeticException) {
            showAnswer("That calculation is undefined, such as division by zero.")
        }
    }

    private fun teach(topic: String) {
        val answerText = when {
            topic.contains("algebra") || topic.contains("math") ->
                "Algebra represents unknown values with symbols. To solve 2x + 3 = 11: subtract 3 from both sides (2x = 8), then divide both sides by 2 (x = 4). The same operation must be applied to both sides to preserve equality."
            topic.contains("physics") || topic.contains("force") ->
                "Newton's second law relates net force, mass, and acceleration: F = m·a. First identify the object's mass in kilograms and its acceleration in metres per second squared; multiply them to get force in newtons. This is a simplified model and assumes classical mechanics."
            topic.contains("chemistry") || topic.contains("atom") ->
                "An atom has a nucleus of protons and neutrons with electrons around it. The proton count defines the element; the electron arrangement influences chemical bonding. Atoms form molecules when bonds hold them together."
            topic.contains("programming") || topic.contains("code") ->
                "A program is a sequence of instructions. Break a task into inputs, transformations, and outputs; express each step clearly, then test normal cases and edge cases. I can explain snippets you paste, but this offline build does not execute code or include a language model."
            topic.contains("scientific method") || topic.contains("science") ->
                "A practical scientific cycle is: ask a focused question, form a testable hypothesis, define variables, collect repeatable observations, analyze uncertainty, and report what the evidence supports. A result should be reproducible and limitations should be stated."
            else -> null
        }
        showAnswer(answerText ?: "That topic is not in my bundled offline lessons yet. Try mathematics, algebra, physics, chemistry, programming, or the scientific method.")
    }

    private fun confirmSave(content: String, research: Boolean) {
        if (content.isBlank()) {
            showAnswer("The note is empty. Provide text after 'remember' or 'research:'.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (research) "Save to research notebook?" else "Save local note?")
            .setMessage("This text will be stored only in ULTRON's private app storage:\n\n$content")
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("SAVE") { _, _ ->
                val key = if (research) "research" else "notes"
                val notes = readEntries(key)
                notes.add("${DateFormat.getDateTimeInstance().format(Date())} — $content")
                prefs.edit().putString(key, JSONArray(notes).toString()).apply()
                log(if (research) "Research entry saved" else "Note saved")
                showAnswer(if (research) "Research entry saved locally." else "Note saved locally.")
            }
            .show()
    }

    private fun showNotes(research: Boolean) {
        val entries = readEntries(if (research) "research" else "notes")
        showAnswer(
            if (entries.isEmpty()) "Your ${if (research) "research notebook" else "notes"} is empty."
            else entries.takeLast(12).joinToString("\n\n").let {
                if (entries.size > 12) "Showing the latest 12 entries:\n\n$it" else it
            }
        )
    }

    private fun readEntries(key: String): MutableList<String> {
        val raw = prefs.getString(key, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            MutableList(array.length()) { index -> array.getString(index) }
        } catch (_: org.json.JSONException) {
            mutableListOf()
        }
    }

    private fun approveApp(packageName: String) {
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
            showAnswer("That does not look like an Android package name.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Approve application?")
            .setMessage("Allow ULTRON to launch $packageName when explicitly asked? ULTRON will not inspect its contents.")
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("APPROVE") { _, _ ->
                val approved = prefs.getStringSet("approved_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
                approved.add(packageName)
                prefs.edit().putStringSet("approved_apps", approved).apply()
                log("App approved: $packageName")
                showAnswer("Approved. Say 'open approved $packageName' to launch it.")
            }
            .show()
    }

    private fun openApprovedApp(packageName: String) {
        val approved = prefs.getStringSet("approved_apps", emptySet()) ?: emptySet()
        if (packageName !in approved) {
            showAnswer("That app is not approved. Approve it first with 'approve app <package>'.")
            return
        }
        try {
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            if (launch == null) {
                showAnswer("Android did not provide a launch intent for that approved app.")
                return
            }
            startActivity(launch)
            log("Approved app launched: $packageName")
        } catch (_: ActivityNotFoundException) {
            showAnswer("Android could not launch that application.")
        } catch (_: SecurityException) {
            showAnswer("Android denied the request to launch that application.")
        }
    }

    private fun launchCamera() {
        try {
            startActivity(Intent("android.media.action.IMAGE_CAPTURE"))
            log("Camera launched by user request")
        } catch (_: ActivityNotFoundException) {
            showAnswer("No camera application is available.")
        } catch (_: SecurityException) {
            showAnswer("Android denied access to the camera application.")
        }
    }

    private fun openSystemSettings() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
            log("Android settings opened")
        } catch (_: ActivityNotFoundException) {
            showAnswer("Android settings could not be opened.")
        }
    }

    private fun showBattery() {
        val intent = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (intent == null) {
            showAnswer("Battery information is unavailable on this device.")
            return
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val statusValue = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        if (level < 0 || scale <= 0) {
            showAnswer("Android did not provide a valid battery level.")
            return
        }
        val percent = level * 100 / scale
        val charging = statusValue == BatteryManager.BATTERY_STATUS_CHARGING ||
            statusValue == BatteryManager.BATTERY_STATUS_FULL
        showAnswer("Battery: $percent%${if (charging) " · charging" else ""}")
    }

    private fun chooseTextFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
        }
        try {
            startActivityForResult(intent, REQ_FILE)
        } catch (_: ActivityNotFoundException) {
            showAnswer("No Android document picker is available.")
        }
    }

    @Deprecated("Uses the platform document picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                val buffer = CharArray(16_384)
                val count = reader.read(buffer)
                if (count < 0) "" else String(buffer, 0, count)
            } ?: ""
            log("User-selected text file read")
            showAnswer(if (content.isBlank()) "The selected file is empty." else content)
        } catch (e: Exception) {
            showAnswer("Could not read the selected file: ${e.localizedMessage ?: "Android reported an error"}.")
        }
    }

    private fun activateVoice() {
        if (emergencyStopped) {
            showAnswer("Emergency stop is active. Resume before activating voice.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showAnswer("On-device speech recognition is unavailable on this device. Voice input is disabled; use the text command box. No online recognizer will be used.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        startOfflineRecognition()
    }

    private fun startOfflineRecognition() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        stopRecognition()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    voiceButton.text = "LISTENING · STOP"
                    status.text = "●  ON-DEVICE LISTENING · TAP TO STOP"
                    startPulse()
                }

                override fun onResults(results: Bundle?) {
                    stopRecognition()
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (spoken.isNullOrBlank()) showAnswer("No speech was recognized.")
                    else {
                        commandInput.setText(spoken)
                        submitCommand(spoken)
                    }
                }

                override fun onError(error: Int) {
                    stopRecognition()
                    showAnswer("On-device speech recognition ended (code $error). Try again or enter a text command.")
                }

                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onRmsChanged(rmsdB: Float) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            startListening(intent)
        }
    }

    private fun stopRecognition() {
        try {
            recognizer?.stopListening()
            recognizer?.destroy()
        } catch (_: IllegalStateException) {
            recognizer?.destroy()
        }
        recognizer = null
        listening = false
        pulse?.cancel()
        if (::voiceButton.isInitialized) voiceButton.text = "ACTIVATE VOICE"
        if (::status.isInitialized && !emergencyStopped) status.text = "●  LOCAL RULE ENGINE  ·  NO NETWORK"
    }

    private fun toggleMute() {
        muted = !muted
        prefs.edit().putBoolean("muted", muted).apply()
        muteButton.text = if (muted) "UNMUTE" else "MUTE"
        if (muted) tts?.stop()
        showAnswer(if (muted) "Voice output muted." else "Voice output enabled if an offline speech voice is installed.")
        log(if (muted) "Voice output muted" else "Voice output unmuted")
    }

    private fun emergencyStop() {
        if (emergencyStopped) {
            emergencyStopped = false
            status.text = "●  LOCAL RULE ENGINE  ·  NO NETWORK"
            showAnswer("Emergency stop cleared. No background service runs when ULTRON is closed.")
            log("Emergency stop cleared")
            return
        }
        emergencyStopped = true
        stopRecognition()
        tts?.stop()
        status.text = "●  EMERGENCY STOP ACTIVE"
        status.setTextColor(RED)
        showAnswer("All ULTRON voice activity stopped. Tap EMERGENCY STOP again to resume.")
        log("Emergency stop activated")
    }

    private fun showSettings() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(4))
        }
        layout.addView(label("Speech speed", 14, TEXT))
        val rate = SeekBar(this).apply {
            max = 150
            progress = ((speechRate - 0.5f) * 100).toInt().coerceIn(0, 150)
        }
        layout.addView(rate)
        layout.addView(label("Speech volume", 14, TEXT).apply { setPadding(0, dp(12), 0, 0) })
        val volume = SeekBar(this).apply { max = 100; progress = (speechVolume * 100).toInt() }
        layout.addView(volume)
        AlertDialog.Builder(this)
            .setTitle("ULTRON settings")
            .setView(layout)
            .setNeutralButton("CLEAR ACTIVITY LOG") { _, _ ->
                AlertDialog.Builder(this).setMessage("Clear ULTRON's local activity log?")
                    .setNegativeButton("CANCEL", null)
                    .setPositiveButton("CLEAR") { _, _ ->
                        prefs.edit().remove("log").apply()
                        log("Activity log cleared")
                        showAnswer("Activity log cleared.")
                    }.show()
            }
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("SAVE") { _, _ ->
                speechRate = 0.5f + rate.progress / 100f
                speechVolume = volume.progress / 100f
                prefs.edit().putFloat("rate", speechRate).putFloat("volume", speechVolume).apply()
                showAnswer("Speech settings saved. Only an installed offline voice can be used.")
            }.show()
    }

    private fun confirmEraseData() {
        AlertDialog.Builder(this)
            .setTitle("Erase ULTRON data?")
            .setMessage("This permanently removes ULTRON's local notes, research notebook, approved apps, and activity log. It does not delete other files.")
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("ERASE") { _, _ ->
                cancelAllReminders()
                prefs.edit().clear().apply()
                muted = false
                speechRate = 0.88f
                speechVolume = 0.82f
                muteButton.text = "MUTE"
                log("ULTRON local data erased")
                showAnswer("ULTRON's local data has been erased. A new activity entry was recorded.")
            }
            .show()
    }

    private fun cancelAllReminders() {
        val entries = readReminderEntries()
        val alarms = getSystemService(ALARM_SERVICE) as AlarmManager
        for (index in 0 until entries.length()) {
            val id = entries.optJSONObject(index)?.optInt("id", -1) ?: -1
            if (id < 0) continue
            val pending = PendingIntent.getBroadcast(
                this, id, Intent(this, ReminderReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pending != null) {
                alarms.cancel(pending)
                pending.cancel()
            }
        }
    }

    private fun showLog() {
        val entries = readEntries("log")
        showAnswer(if (entries.isEmpty()) "Activity log is empty." else entries.takeLast(30).joinToString("\n"))
    }

    private fun log(message: String) {
        val entries = readEntries("log")
        entries.add("${DateFormat.getDateTimeInstance().format(Date())} · $message")
        prefs.edit().putString("log", JSONArray(entries.takeLast(100)).toString()).apply()
    }

    private fun showAnswer(text: String) {
        if (::answer.isInitialized) answer.text = text
        if (!muted && !emergencyStopped && ttsReady) {
            val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, speechVolume) }
            tts?.speak(text.take(600), TextToSpeech.QUEUE_FLUSH, params, "ultron-response")
        }
    }

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) return
        val engine = tts ?: return
        engine.language = Locale.getDefault()
        offlineVoice = engine.voices?.firstOrNull {
            !it.isNetworkConnectionRequired && it.locale.language == Locale.getDefault().language
        } ?: engine.voices?.firstOrNull { !it.isNetworkConnectionRequired }
        if (offlineVoice == null) {
            status.post {
                if (::status.isInitialized) status.text = "●  LOCAL RULE ENGINE  ·  OFFLINE VOICE NOT INSTALLED"
            }
            ttsReady = false
            return
        }
        engine.voice = offlineVoice
        engine.setSpeechRate(speechRate)
        engine.setPitch(0.78f)
        ttsReady = true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startOfflineRecognition()
            else showAnswer("Microphone permission was denied. Voice is off; text commands remain available.")
        } else if (requestCode == REQ_NOTIFICATIONS) {
            val reminder = pendingReminder
            pendingReminder = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && reminder != null) {
                scheduleReminder(reminder.first, reminder.second)
            } else showAnswer("Notification permission was denied. The reminder was not scheduled.")
        }
    }

    override fun onPause() {
        stopRecognition()
        tts?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        stopRecognition()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun startPulse() {
        pulse?.cancel()
        pulse = ValueAnimator.ofFloat(0.88f, 1.08f).apply {
            duration = 750
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { core.scaleX = it.animatedValue as Float; core.scaleY = core.scaleX }
            start()
        }
    }

    private fun systemStatusCard(): LinearLayout {
        val card = dashboardCard("SYSTEM STATUS")
        status = label("LOCAL ENGINE", 9, 0xFFFF6666.toInt(), true)
        card.addView(status)
        card.addView(label("SYSTEMS  ·  STABLE", 7, MUTED))
        card.addView(label("NETWORK  ·  OFFLINE", 7, MUTED))
        card.addView(label("MIC  ·  LOCAL ONLY", 7, MUTED))
        card.addView(label("THREAT  ·  NONE", 7, MUTED))
        return card
    }

    private fun capabilitiesCard(): LinearLayout {
        val card = dashboardCard("AI CAPABILITIES")
        val entries = arrayOf(
            "LEARNING" to "100%",
            "ADAPTATION" to "100%",
            "STRATEGY" to "100%",
            "COMBAT" to "100%",
            "TECH CONTROL" to "100%",
            "NETWORK" to "LOCAL"
        )
        entries.forEach { (name, value) ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(label(name, 7, 0xFFB9BEC2.toInt(), true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(label(value, 7, 0xFFFF7777.toInt(), true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(row)
        }
        return card
    }

    private fun objectiveCard(): LinearLayout {
        val card = dashboardCard("OBJECTIVE")
        card.addView(label("PROTECT THE CORE", 8, 0xFFE0E2E4.toInt(), true).apply {
            gravity = Gravity.CENTER
        })
        card.addView(label("MISSION PROTOCOL", 8, 0xFFE0E2E4.toInt(), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        })
        listOf("ANALYZE", "IMPROVE", "CONTROL", "ADAPT").forEach {
            card.addView(label("· $it", 7, MUTED))
        }
        return card
    }

    private fun powerCard(): LinearLayout {
        val card = dashboardCard("POWER CORE")
        val ring = TextView(this).apply {
            text = "100%"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFA6A6.toInt())
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(8))
        }
        card.addView(ring)
        return card
    }

    private fun activityCard(): LinearLayout {
        val card = dashboardCard(null).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val entries = readEntries("log").takeLast(5)
        if (entries.isEmpty()) {
            card.addView(label("SYSTEM  ·  READY", 7, MUTED))
        } else {
            entries.forEach { card.addView(label(it.take(90), 7, MUTED)) }
        }
        return card
    }

    private fun dashboardCard(title: String?): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = GradientDrawable().apply {
                setColor(CARD)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), 0xFF5A171C.toInt())
            }
            title?.let {
                addView(label(it, 9, 0xFFFF5555.toInt(), true).apply {
                    setPadding(0, 0, 0, dp(5))
                })
            }
        }.also {
            it.layoutParams = marginParams(top = 4, bottom = 4)
        }
    }

    private fun cardColumn() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(CARD, 12)
    }

    private fun buttonRow(vararg buttons: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach { button ->
            addView(button, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginEnd = dp(6)
            })
        }
    }

    private fun actionButton(text: String, prominent: Boolean = false, click: () -> Unit) =
        Button(this).apply {
            this.text = text
            textSize = 11f
            isAllCaps = false
            setTextColor(if (prominent) 0xFFFFF4F4.toInt() else TEXT)
            background = rounded(if (prominent) 0xFF65151D.toInt() else 0xFF1A1D20.toInt(), 10)
            setOnClickListener { click() }
        }

    private fun label(text: String, size: Int, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun marginParams(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private inner class CoreView : View(this@MainActivity) {
        private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF3434.toInt()
            style = Paint.Style.FILL
        }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x55FF3434
            style = Paint.Style.FILL
        }
        private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF17191B.toInt()
            style = Paint.Style.FILL
        }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB6BBC0.toInt()
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
        }
        private val bright = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFEEEE.toInt()
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = kotlin.math.min(width, height) * 0.42f
            canvas.drawCircle(cx, cy, radius, dark)
            canvas.drawCircle(cx, cy, radius + dp(7), line)
            canvas.drawCircle(cx, cy, radius - dp(10), glow)

            val plates = 8
            for (i in 0 until plates) {
                val angle = Math.toRadians((i * 45 - 90).toDouble()).toFloat()
                val px = cx + kotlin.math.cos(angle) * radius * 0.82f
                val py = cy + kotlin.math.sin(angle) * radius * 0.82f
                canvas.drawCircle(px, py, dp(9).toFloat(), red)
                canvas.drawCircle(px, py, dp(4).toFloat(), dark)
            }

            val eyeY = cy - dp(12)
            canvas.drawOval(cx - dp(42).toFloat(), eyeY - dp(13).toFloat(),
                cx - dp(8).toFloat(), eyeY + dp(13).toFloat(), red)
            canvas.drawOval(cx + dp(8).toFloat(), eyeY - dp(13).toFloat(),
                cx + dp(42).toFloat(), eyeY + dp(13).toFloat(), red)
            canvas.drawCircle(cx - dp(25).toFloat(), eyeY, dp(5).toFloat(), bright)
            canvas.drawCircle(cx + dp(25).toFloat(), eyeY, dp(5).toFloat(), bright)

            canvas.drawLine(cx - dp(28).toFloat(), cy + dp(22).toFloat(),
                cx - dp(10).toFloat(), cy + dp(42).toFloat(), red)
            canvas.drawLine(cx - dp(10).toFloat(), cy + dp(42).toFloat(),
                cx + dp(10).toFloat(), cy + dp(42).toFloat(), red)
            canvas.drawLine(cx + dp(10).toFloat(), cy + dp(42).toFloat(),
                cx + dp(28).toFloat(), cy + dp(22).toFloat(), red)
            canvas.drawCircle(cx, cy, dp(5).toFloat(), bright)
        }
    }

    private inner class WaveView : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RED
            strokeWidth = dp(3).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private var phase = 0f
        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            animator.start()
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val mid = height / 2f
            val count = 27
            val gap = width.toFloat() / (count + 1)
            for (index in 0 until count) {
                val wave = kotlin.math.abs(kotlin.math.sin(index * 0.52 + phase * Math.PI * 2)).toFloat()
                val height = dp(3).toFloat() + wave * dp(if (listening) 21 else 10)
                val x = gap * (index + 1)
                canvas.drawLine(x, mid - height / 2, x, mid + height / 2, paint)
            }
        }
    }
}

private class ArithmeticParser(private val input: String) {
    private var position = 0

    fun parse(): Double {
        if (input.isBlank() || input.length > 120) throw IllegalArgumentException()
        val value = expression()
        skipSpaces()
        if (position != input.length || !value.isFinite()) throw IllegalArgumentException()
        return value
    }

    private fun expression(): Double {
        var value = term()
        while (true) {
            skipSpaces()
            value = when {
                consume('+') -> value + term()
                consume('-') -> value - term()
                else -> return value
            }
        }
    }

    private fun term(): Double {
        var value = factor()
        while (true) {
            skipSpaces()
            when {
                consume('*') -> value *= factor()
                consume('/') -> {
                    val divisor = factor()
                    if (divisor == 0.0) throw ArithmeticException()
                    value /= divisor
                }
                else -> return value
            }
        }
    }

    private fun factor(): Double {
        skipSpaces()
        if (consume('+')) return factor()
        if (consume('-')) return -factor()
        if (consume('(')) {
            val value = expression()
            skipSpaces()
            if (!consume(')')) throw IllegalArgumentException()
            return value
        }
        val start = position
        while (position < input.length && (input[position].isDigit() || input[position] == '.')) position++
        if (position == start) throw IllegalArgumentException()
        return input.substring(start, position).toDoubleOrNull() ?: throw IllegalArgumentException()
    }

    private fun consume(character: Char): Boolean {
        if (position < input.length && input[position] == character) {
            position++
            return true
        }
        return false
    }

    private fun skipSpaces() {
        while (position < input.length && input[position].isWhitespace()) position++
    }
}
