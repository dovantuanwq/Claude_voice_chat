package com.fakeclaude

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.view.View

/**
 * Mimics the Claude app chat screen: message list, an input box, a Send button that is
 * disabled while empty, and a Stop button visible while the reply streams in word by word.
 * The reply contains a code block to exercise the "skip code" option.
 */
class ChatActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply { text = "Android application dev" })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        list.addView(TextView(this).apply { text = "Tin nhắn cũ từ trước, không được đọc." })

        val bar = LinearLayout(this)
        val input = EditText(this).apply { hint = "Nhập / để xem lệnh" }
        val mic = ImageButton(this).apply {
            contentDescription = "Dictate"
            setImageResource(android.R.drawable.ic_btn_speak_now)
        }
        val send = ImageButton(this).apply {
            contentDescription = "Send message"
            setImageResource(android.R.drawable.ic_menu_send)
            isEnabled = false
        }
        val stop = ImageButton(this).apply {
            contentDescription = "Stop response"
            setImageResource(android.R.drawable.ic_media_pause)
            visibility = View.GONE
        }
        bar.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(mic); bar.addView(send); bar.addView(stop)
        root.addView(bar)
        setContentView(root)

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { send.isEnabled = !s.isNullOrBlank() }
        })

        var streaming: Runnable? = null
        stop.setOnClickListener {
            streaming?.let { handler.removeCallbacks(it) }
            stop.visibility = View.GONE; send.visibility = View.VISIBLE
        }
        send.setOnClickListener {
            val msg = input.text.toString()
            input.setText("")
            list.addView(TextView(this).apply { text = msg })
            val reply = TextView(this)
            list.addView(reply)
            val code = TextView(this).apply { visibility = View.GONE; text = "fun main() { println(\"hi\"); val x = a[0] }" }
            list.addView(code)
            val words = "Bạn đã nói: $msg. Đây là câu thứ hai của câu trả lời thử nghiệm!".split(" ")
            send.visibility = View.GONE; stop.visibility = View.VISIBLE
            var i = 0
            streaming = object : Runnable {
                override fun run() {
                    if (i < words.size) {
                        reply.text = words.subList(0, ++i).joinToString(" ")
                        if (i == words.size / 2) code.visibility = View.VISIBLE
                        scroll.fullScroll(View.FOCUS_DOWN)
                        handler.postDelayed(this, 120)
                    } else {
                        list.addView(TextView(this@ChatActivity).apply { text = "Copy" })
                        stop.visibility = View.GONE; send.visibility = View.VISIBLE
                    }
                }
            }
            // "Thinking" pause before the first word, like the real app.
            handler.postDelayed(streaming!!, 1500)
        }
    }
}
