package com.dashhome.tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamAuthResult
import com.dashhome.tv.core.sources.xtream.XtreamException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Cadastro da conta Xtream: valida no servidor, salva cifrada e baixa a lista de canais. */
class LoginActivity : Activity() {

    private val container get() = (application as DashApplication).container
    private val scope = MainScope()

    private lateinit var server: EditText
    private lateinit var user: EditText
    private lateinit var password: EditText
    private lateinit var submit: Button
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        server = findViewById(R.id.login_server)
        user = findViewById(R.id.login_user)
        password = findViewById(R.id.login_password)
        submit = findViewById(R.id.login_submit)
        status = findViewById(R.id.login_status)

        submit.setOnClickListener { login() }
        password.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                login()
                true
            } else {
                false
            }
        }
        server.requestFocus()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun login() {
        if (!submit.isEnabled) return
        hideKeyboard()

        val account = try {
            XtreamAccount.fromInput(server.text.toString(), user.text.toString(), password.text.toString())
        } catch (e: IllegalArgumentException) {
            status.text = e.message
            return
        }

        setBusy(true)
        status.setText(R.string.login_checking)
        scope.launch {
            when (val result = container.xtream.authenticate(account)) {
                is XtreamAuthResult.Success -> {
                    container.accounts.save(account, result.info)
                    downloadChannelsAndOpen(account)
                }
                XtreamAuthResult.InvalidCredentials -> fail(getString(R.string.login_invalid))
                is XtreamAuthResult.Inactive -> fail(
                    if (result.status.equals("Expired", ignoreCase = true)) {
                        getString(R.string.login_expired)
                    } else {
                        getString(R.string.login_inactive, result.status)
                    },
                )
                is XtreamAuthResult.Failure -> fail(result.message)
            }
        }
    }

    private suspend fun downloadChannelsAndOpen(account: XtreamAccount) {
        status.setText(R.string.login_downloading)
        try {
            container.live.sync(account) { count ->
                runOnUiThread { status.text = getString(R.string.login_downloading_count, count) }
            }
            container.accounts.lastSyncAtMillis = System.currentTimeMillis()
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
            finish()
        } catch (e: XtreamException) {
            fail(getString(R.string.login_sync_failed, e.message))
        }
    }

    private fun fail(message: String) {
        status.text = message
        setBusy(false)
    }

    private fun setBusy(busy: Boolean) {
        submit.isEnabled = !busy
        server.isEnabled = !busy
        user.isEnabled = !busy
        password.isEnabled = !busy
        if (!busy) submit.requestFocus()
    }

    private fun hideKeyboard() {
        val focused: View = currentFocus ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(focused.windowToken, 0)
    }
}
