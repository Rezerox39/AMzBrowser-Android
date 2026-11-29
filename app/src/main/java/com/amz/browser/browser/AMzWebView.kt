package com.amz.browser.browser

import android.content.Context
import android.content.MutableContextWrapper
import android.view.View
import android.webkit.WebView

/**
 * WebView whose Context can follow the hosting Activity across recreations.
 *
 * Construction uses the application Context so the ViewModel-owned WebView never
 * pins a destroyed Activity. While attached, the wrapper's base Context is
 * switched to the current Activity so dialogs, selects and file choosers work.
 */
class AMzWebView(context: Context) : WebView(MutableContextWrapper(context.applicationContext)) {

    private val appContext = context.applicationContext
    private val wrapper = this.context as MutableContextWrapper
    private var activityContext: Context = context

    init {
        addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                wrapper.baseContext = activityContext
            }

            override fun onViewDetachedFromWindow(v: View) {
                wrapper.baseContext = appContext
            }
        })
    }

    /** Called by the composable host whenever the Activity Context is replaced. */
    fun setActivityContext(context: Context) {
        activityContext = context
        if (isAttachedToWindow) wrapper.baseContext = activityContext
    }
}
