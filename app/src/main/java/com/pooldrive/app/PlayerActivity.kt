package com.pooldrive.app

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView

/** Plays video or audio while it streams, without saving the whole file first. */
class PlayerActivity : Activity() {
    private lateinit var video: VideoView
    private var position = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        position = savedInstanceState?.getInt("position") ?: 0
        video = VideoView(this)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        setContentView(root)
        val controls = MediaController(this)
        controls.setAnchorView(video)
        video.setMediaController(controls)
        video.setOnPreparedListener { controls.show() }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Can't play this here. Use Download instead.", Toast.LENGTH_LONG).show()
            finish()
            true
        }
        video.setVideoURI(
            Uri.parse(intent.getStringExtra("url")),
            intent.getStringExtra("auth").orEmpty().let { if (it.isEmpty()) emptyMap() else mapOf("Authorization" to it) }
        )
    }

    override fun onResume() {
        super.onResume()
        video.seekTo(position)
        video.start()
    }

    override fun onPause() {
        position = video.currentPosition
        video.pause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("position", position)
    }
}
