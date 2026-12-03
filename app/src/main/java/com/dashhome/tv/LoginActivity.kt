package com.dashhome.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.dashhome.tv.core.data.account.AccountRepository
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
    private lateinit var epgLink: EditText
    private lateinit var saveEpg: Button
    private lateinit var erase: Button
    private lateinit var refresh: Button
    private lateinit var activeSource: TextView
    private lateinit var activeDetail: TextView
    private lateinit var guideStatus: TextView

    /** Menu de seções → conteúdo de cada uma. */
    private lateinit var sections: List<Pair<View, View>>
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
        epgLink = findViewById(R.id.login_epg)
        saveEpg = findViewById(R.id.login_save_epg)
        erase = findViewById(R.id.login_erase)
        epgLink.setText(container.accounts.epgOverride.orEmpty())
        refresh = findViewById(R.id.login_refresh)
        activeSource = findViewById(R.id.login_active_source)
        activeDetail = findViewById(R.id.login_active_detail)
        guideStatus = findViewById(R.id.guide_status)
        findViewById<TextView>(R.id.about_version).text = getString(R.string.settings_version, BuildConfig.VERSION_NAME)
        sections = listOf(
            findViewById<View>(R.id.nav_source) to findViewById<View>(R.id.section_source),
            findViewById<View>(R.id.nav_guide) to findViewById<View>(R.id.section_guide),
            findViewById<View>(R.id.nav_engine) to findViewById<View>(R.id.section_engine),
            findViewById<View>(R.id.nav_about) to findViewById<View>(R.id.section_about),
        )
        for ((nav, section) in sections) {
            // TV: focar o item do menu já mostra a seção; OK (ou →) entra nela.
            nav.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) showSection(section) }
            nav.setOnClickListener {
                showSection(section)
                section.requestFocus(View.FOCUS_DOWN)
            }
        }
        refresh.setOnClickListener { refreshNow() }

        submit.setOnClickListener { login() }
        pickFile.setOnClickListener { chooseFile() }
        usePublic.setOnClickListener { loadPublicChannels() }
        openEngine.setOnClickListener { startActivity(Intent(this, EngineActivity::class.java)) }
        saveEpg.setOnClickListener { saveEpgLink() }
        erase.setOnClickListener { confirmErase() }
        password.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                login()
                true
            } else {
                false
            }
        }
        showSection(sections.first().second)
        sections.first().first.requestFocus()
        scope.launch { showActiveSource() }
    }

    /**
     * ← no conteúdo volta para o item da seção aberta. Sem isso, o foco ia para o item do menu
     * mais próximo na tela (outra seção), e focar um item abre a seção dele.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN) {
            val focused = currentFocus
            val activeNav = sections.firstOrNull { it.first.isActivated }?.first
            // Num campo com texto, ← move o cursor até o começo antes de sair.
            val cursorCanMove = focused is EditText && focused.selectionStart > 0
            if (focused != null && activeNav != null && !cursorCanMove && sections.none { it.first === focused }) {
                val target = focused.focusSearch(View.FOCUS_LEFT)
                if (target != null && sections.any { it.first === target }) {
                    activeNav.requestFocus()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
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

    private fun showSection(section: View) {
        for ((nav, content) in sections) {
            val open = content === section
            content.visibility = if (open) View.VISIBLE else View.GONE
            nav.isActivated = open
        }
        if (section.id == R.id.section_guide) {
            val programs = container.epg.programs
            guideStatus.text = if (programs > 0) {
                getString(R.string.settings_epg_status, programs)
            } else {
                getString(R.string.settings_epg_empty)
            }
        }
    }

    /** Cartão "Ativa: …": qual fonte, quantos canais e quando atualizou (nunca link nem usuário). */
    private suspend fun showActiveSource() {
        activeSource.text = when (val source = container.accounts.source()) {
            AccountRepository.Source.PublicFree -> getString(R.string.source_public)
            is AccountRepository.Source.M3u -> getString(R.string.source_m3u)
            is AccountRepository.Source.M3uFile -> getString(R.string.source_file, source.name)
            is AccountRepository.Source.Xtream ->
                getString(R.string.source_xtream, Uri.parse(source.account.serverUrl).host.orEmpty())
            null -> getString(R.string.source_none)
        }
        val count = container.live.channelCount()
        val syncedAt = container.accounts.lastSyncAtMillis
        activeDetail.text = if (syncedAt > 0) {
            val date = java.util.Date(syncedAt)
            val stamp = DateFormat.getMediumDateFormat(this).format(date) + " " +
                DateFormat.getTimeFormat(this).format(date)
            getString(R.string.source_detail, count, stamp)
        } else {
            getString(R.string.source_detail_count, count)
        }
        refresh.isEnabled = container.accounts.source() != null
    }

    /** "Atualizar agora": baixa a lista ativa de novo e volta para a Home. */
    private fun refreshNow() {
        if (!submit.isEnabled) return
        setBusy(true)
        scope.launch {
            val outcome = container.importer.refresh { message -> runOnUiThread { status.text = message } }
            when (outcome) {
                is SourceImporter.Outcome.Imported, SourceImporter.Outcome.NotModified -> openHome()
                is SourceImporter.Outcome.Error -> fail(outcome.message)
            }
        }
    }

    /** Link de guia próprio (vazio = usa o guia que a lista indica). */
    private fun saveEpgLink() {
        val link = epgLink.text.toString().trim()
        if (link.isNotEmpty() && !link.startsWith("http://", ignoreCase = true) &&
            !link.startsWith("https://", ignoreCase = true)
        ) {
            status.setText(R.string.settings_epg_invalid)
            return
        }
        hideKeyboard()
        container.accounts.epgOverride = link
        status.setText(if (link.isEmpty()) R.string.settings_epg_cleared else R.string.settings_epg_saved)
    }

    private fun confirmErase() {
        if (!submit.isEnabled) return
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_erase_title)
            .setMessage(R.string.settings_erase_message)
            .setPositiveButton(R.string.settings_erase_confirm) { _, _ -> eraseAll() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            // No controle remoto, um OK por reflexo não pode apagar tudo: o foco começa em Cancelar.
            .getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    /** Apaga conta, lista, favoritos, recentes e guia; a Home reabre com os canais públicos. */
    private fun eraseAll() {
        hideKeyboard()
        setBusy(true)
        scope.launch {
            container.accounts.eraseAll()
            container.live.clear()
            container.epg.clear()
            openHome()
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
        epgLink.isEnabled = !busy
        saveEpg.isEnabled = !busy
        erase.isEnabled = !busy
        refresh.isEnabled = !busy && container.accounts.source() != null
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
