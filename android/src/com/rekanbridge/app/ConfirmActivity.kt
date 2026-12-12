package com.rekanbridge.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sensitive-action confirmation gate. The command execution thread waits
 * here until the user answers on the phone or 60 seconds pass (= deny).
 */
object ConfirmGate {
    const val DENY = 0
    const val ALLOW_ONCE = 1
    const val ALLOW_SESSION = 2

    @Volatile var activity: ConfirmActivity? = null
    private var latch: CountDownLatch? = null
    @Volatile private var choice: Int = DENY
    private val answered = java.util.concurrent.atomic.AtomicBoolean(false)

    @Synchronized
    fun request(ctx: Context, summary: String): Int {
        val l = CountDownLatch(1)
        latch = l
        choice = DENY
        answered.set(false)
        val intent = Intent(ctx, ConfirmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("summary", summary)
        ctx.startActivity(intent)
        val answered = l.await(60, TimeUnit.SECONDS)
        if (!answered) {
            activity?.let { a -> a.runOnUiThread { a.finish() } }
            return DENY
        }
        return choice
    }

    /** Only the first answer counts; onDestroy after a button press does not override it. */
    fun answer(c: Int) {
        if (answered.compareAndSet(false, true)) {
            choice = c
            latch?.countDown()
        }
    }
}

class ConfirmActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ConfirmGate.activity = this
        val summary = intent.getStringExtra("summary") ?: "Sensitive action"

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#66000000"))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#1C1F24"))
            }
        }
        card.addView(TextView(this).apply {
            text = "Allow this action?"
            setTextColor(Color.parseColor("#ECEFF1"))
            textSize = 18f
        })
        card.addView(TextView(this).apply {
            text = summary
            setTextColor(Color.parseColor("#C7CDD3"))
            textSize = 15f
            setPadding(0, dp(10), 0, dp(4))
        })
        card.addView(TextView(this).apply {
            text = "With no answer within 60 seconds, the action is denied automatically."
            setTextColor(Color.parseColor("#9AA3AB"))
            textSize = 13f
            setPadding(0, 0, 0, dp(16))
        })
        card.addView(actionButton("Allow once", accent = true) {
            ConfirmGate.answer(ConfirmGate.ALLOW_ONCE); finish()
        })
        card.addView(actionButton("Allow for this session", accent = false) {
            ConfirmGate.answer(ConfirmGate.ALLOW_SESSION); finish()
        })
        card.addView(actionButton("Deny", accent = false) {
            ConfirmGate.answer(ConfirmGate.DENY); finish()
        })

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            leftMargin = dp(24); rightMargin = dp(24)
        }
        root.addView(card, params)
        setContentView(root)
    }

    private fun actionButton(label: String, accent: Boolean, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            setTextColor(if (accent) Color.parseColor("#0B0D10") else Color.parseColor("#ECEFF1"))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor(if (accent) "#2DBE9B" else "#2A2E35"))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(8)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    override fun onDestroy() {
        if (ConfirmGate.activity === this) ConfirmGate.activity = null
        // Closing without a choice (Back button / destroyed by the system) = deny.
        ConfirmGate.answer(ConfirmGate.DENY)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
