package com.samadhi.locktarget

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** The app scripts/e2e.py locks: it only needs to exist and be launchable. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "locked target" })
    }
}
