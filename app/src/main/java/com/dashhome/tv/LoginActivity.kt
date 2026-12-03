package com.dashhome.tv

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Cadastro da fonte: link de lista M3U (só o link) ou conta Xtream (servidor + usuário + senha,
 * ou o link get.php). Valida, baixa os canais e salva a fonte cifrada.
 */
class LoginActivity : Activity() {

    private val container get() = (application as DashApplication).container
    private val scope = MainScope()

    private lateinit var server: EditText
    private lateinit var user: EditText
    private lateinit var password: EditText
    private lateinit var submit: Button
    private lateinit var pickFile: Button
    private lateinit var usePublic: Button
    private lateinit var openEngine: Button
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        server = findViewById(R.id.login_server)
        user = findViewById(R.id.login_user)
        password = findViewById(R.id.login_password)
        submit = findViewById(R.id.login_submit)
        pickFile = findViewById(R.id.login_pick_file)
        usePublic = findViewById(R.id.login_use_public)
        openEngine = findViewById(R.id.login_open_engine)
        status = findViewById(R.id.login_status)

        submit.setOnClickListener { login() }
        pickFile.setOnClickListener { chooseFile() }
        usePublic.setOnClickListener { loadPublicChannels() }
        openEngine.setOnClickListener { startActivity(Intent(this, EngineActivity::class.java)) }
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
        setBusy(true)
        scope.launch {
            val outcome = container.importer.importLink(
                link = server.text.toString(),
                user = user.text.toString(),
                password = password.text.toString(),
            ) { message -> runOnUiThread { status.text = message } }
            when (outcome) {
                is SourceImporter.Outcome.Imported, SourceImporter.Outcome.NotModified -> openHome()
                is SourceImporter.Outcome.Error -> fail(outcome.message)
            }
        }
    }

    /** Seletor de arquivos do sistema (sem permissão de armazenamento). Boxes de TV nem sempre têm um. */
    private fun chooseFile() {
        if (!submit.isEnabled) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
        try {
            startActivityForResult(intent, REQUEST_FILE)
        } catch (e: ActivityNotFoundException) {
            status.setText(R.string.login_no_picker)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        setBusy(true)
        scope.launch {
            val outcome = container.importer.importFile(uri) { message -> runOnUiThread { status.text = message } }
            when (outcome) {
                is SourceImporter.Outcome.Imported, SourceImporter.Outcome.NotModified -> openHome()
                is SourceImporter.Outcome.Error -> fail(outcome.message)
            }
        }
    }

    private fun loadPublicChannels() {
        if (!submit.isEnabled) return
        hideKeyboard()
        setBusy(true)
        scope.launch {
            val outcome = container.importer.importPublicFree { message ->
                runOnUiThread { status.text = message }
            }
            when (outcome) {
                is SourceImporter.Outcome.Imported, SourceImporter.Outcome.NotModified -> openHome()
                is SourceImporter.Outcome.Error -> fail(outcome.message)
            }
        }
    }

    private fun openHome() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        finish()
    }

    private fun fail(message: String) {
        status.text = message
        setBusy(false)
    }

    private fun setBusy(busy: Boolean) {
        submit.isEnabled = !busy
        pickFile.isEnabled = !busy
        usePublic.isEnabled = !busy
        openEngine.isEnabled = !busy
        server.isEnabled = !busy
        user.isEnabled = !busy
        password.isEnabled = !busy
        if (!busy) submit.requestFocus()
    }

    private fun hideKeyboard() {
        val focused: View = currentFocus ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(focused.windowToken, 0)
    }

    private companion object {
        const val REQUEST_FILE = 1
    }
}
