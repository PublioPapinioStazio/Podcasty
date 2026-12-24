package org.ppstazio.podcasty

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding

/** L'unica schermata: il tasto che avvia la sequenza e il riepilogo di com'è andata. */
class MainActivity : AppCompatActivity() {

    private lateinit var serviceStatus: TextView
    private lateinit var serviceEnable: Button
    private lateinit var start: Button
    private lateinit var reportTitle: TextView
    private lateinit var reportBody: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        serviceStatus = findViewById(R.id.service_status)
        serviceEnable = findViewById(R.id.service_enable)
        start = findViewById(R.id.start)
        reportTitle = findViewById(R.id.report_title)
        reportBody = findViewById(R.id.report_body)

        val content = findViewById<View>(R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        serviceEnable.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        start.setOnClickListener {
            RunState.service?.start()?.let { error ->
                Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            }
            refresh()
        }
    }

    override fun onStart() {
        super.onStart()
        RunState.onChange = ::refresh
        refresh()
    }

    override fun onStop() {
        RunState.onChange = null
        super.onStop()
    }

    private fun refresh() {
        val service = RunState.service
        val running = service?.isRunning == true
        serviceStatus.isVisible = service == null
        serviceEnable.isVisible = service == null
        start.isEnabled = service != null && !running
        start.setText(if (running) R.string.running else R.string.start)
        showReport(RunState.report.takeUnless { running })
    }

    private fun showReport(report: Report?) {
        reportTitle.isVisible = report != null
        reportBody.isVisible = report != null
        if (report == null) return
        reportTitle.setText(
            when {
                report.stopReason != null -> R.string.report_stopped
                report.success -> R.string.report_success
                else -> R.string.report_problems
            }
        )
        reportBody.text = buildString {
            report.stopReason?.let { append(it.replaceFirstChar(Char::uppercase)).append("\n\n") }
            append(
                getString(
                    R.string.report_counts, report.count(Result.CHANGED),
                    report.count(Result.ALREADY_OK), report.count(Result.FAILED)
                )
            )
            val failed = report.outcomes.filter { it.result == Result.FAILED }
            if (failed.isNotEmpty()) {
                append("\n\n").append(getString(R.string.report_failed_title))
                failed.forEach {
                    append("\n• ").append(getString(R.string.report_failed_row, it.title, it.detail))
                }
            }
        }
    }
}
