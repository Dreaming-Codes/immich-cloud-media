package codes.dreaming.cloudmedia.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.security.KeyChain
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import codes.dreaming.cloudmedia.R
import codes.dreaming.cloudmedia.databinding.ActivityLoginBinding
import codes.dreaming.cloudmedia.network.ApiClient
import codes.dreaming.cloudmedia.network.apiBase
import codes.dreaming.cloudmedia.util.CloudProviderCommand
import codes.dreaming.cloudmedia.util.ShizukuHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class LoginActivity : AppCompatActivity() {
    private lateinit var binding: ActivityLoginBinding
    private enum class AuthMode { API_KEY, PASSWORD, SSO }
    private var authMode = AuthMode.PASSWORD
    private var pendingAction: (() -> Unit)? = null

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { updateMediaPermissionUi() }

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 100
        private const val SHIZUKU_PLAY_STORE_URL =
            "https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api"

        private val MEDIA_PERMISSIONS = arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { updateShizukuUi() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { updateShizukuUi() }
    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    pendingAction?.invoke()
                } else {
                    showShizukuStatus(getString(R.string.shizuku_permission_denied), isError = true)
                }
                pendingAction = null
                updateShizukuUi()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ApiClient.initialize(this)

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toggleAuthMode.setOnClickListener {
            authMode = AuthMode.entries[(authMode.ordinal + 1) % AuthMode.entries.size]
            updateAuthModeUi()
        }

        binding.certificateButton.setOnClickListener { selectCertificate() }

        binding.loginButton.setOnClickListener { performLogin() }
        binding.saveLanUrl.setOnClickListener { saveLanUrl() }
        binding.logoutButton.setOnClickListener { performLogout() }

        val enableCommand = CloudProviderCommand.enable.joinToString("\n") { "adb shell $it" }
        val disableCommand = CloudProviderCommand.disable.joinToString("\n") { "adb shell $it" }
        binding.enableCommandText.text = enableCommand
        binding.disableCommandText.text = disableCommand
        binding.copyEnableCommand.setOnClickListener { copyToClipboard(enableCommand) }
        binding.copyDisableCommand.setOnClickListener { copyToClipboard(disableCommand) }
        if (CloudProviderCommand.needsReboot) {
            binding.adbSetupFooter.text = withRebootNote(getString(R.string.adb_setup_footer))
        }

        // Shizuku setup
        Shizuku.addBinderReceivedListener(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        binding.shizukuEnableButton.setOnClickListener {
            executeWithShizukuPermission { performShizukuEnable() }
        }
        binding.shizukuDisableButton.setOnClickListener {
            executeWithShizukuPermission { performShizukuDisable() }
        }
        binding.shizukuGetButton.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_PLAY_STORE_URL)))
        }

        binding.mediaPermissionButton.setOnClickListener {
            requestMediaPermissions()
        }

        updateUiState()
        updateShizukuUi()
        updateMediaPermissionUi()
        if (savedInstanceState == null) handleOAuthCallback(intent)
    }

    override fun onResume() {
        super.onResume()
        updateMediaPermissionUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
    }

    private fun updateShizukuUi() {
        val available = ShizukuHelper.isShizukuAvailable()

        binding.shizukuEnableButton.isEnabled = available
        binding.shizukuDisableButton.isEnabled = available

        if (!available) {
            showShizukuStatus(getString(R.string.shizuku_not_running), isError = false)
            binding.shizukuGetButton.visibility = View.VISIBLE
        } else {
            showShizukuStatus(getString(R.string.shizuku_ready), isError = false)
            binding.shizukuGetButton.visibility = View.GONE
        }
    }

    private fun showShizukuStatus(message: String, isError: Boolean) {
        binding.shizukuStatusText.text = message
        binding.shizukuStatusText.visibility = View.VISIBLE
        binding.shizukuStatusText.setTextColor(
            getColor(if (isError) com.google.android.material.R.color.design_default_color_error else android.R.color.secondary_text_dark)
        )
    }

    private fun executeWithShizukuPermission(action: () -> Unit) {
        if (!ShizukuHelper.isShizukuAvailable()) {
            updateShizukuUi()
            return
        }
        if (ShizukuHelper.isPermissionGranted()) {
            action()
        } else {
            pendingAction = action
            ShizukuHelper.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }
    }

    private fun performShizukuEnable() {
        binding.shizukuEnableButton.isEnabled = false
        binding.shizukuDisableButton.isEnabled = false
        lifecycleScope.launch {
            val result = ShizukuHelper.enableProvider()
            binding.shizukuEnableButton.isEnabled = true
            binding.shizukuDisableButton.isEnabled = true
            result.fold(
                onSuccess = {
                    showShizukuStatus(withRebootNote(getString(R.string.shizuku_enable_success)), isError = false)
                },
                onFailure = { e ->
                    showShizukuStatus(getString(R.string.shizuku_error, e.message), isError = true)
                }
            )
        }
    }

    private fun performShizukuDisable() {
        binding.shizukuEnableButton.isEnabled = false
        binding.shizukuDisableButton.isEnabled = false
        lifecycleScope.launch {
            val result = ShizukuHelper.disableProvider()
            binding.shizukuEnableButton.isEnabled = true
            binding.shizukuDisableButton.isEnabled = true
            result.fold(
                onSuccess = {
                    showShizukuStatus(withRebootNote(getString(R.string.shizuku_disable_success)), isError = false)
                },
                onFailure = { e ->
                    showShizukuStatus(getString(R.string.shizuku_error, e.message), isError = true)
                }
            )
        }
    }

    private fun updateAuthModeUi() {
        when (authMode) {
            AuthMode.API_KEY -> {
                binding.credentialsContainer.visibility = View.GONE
                binding.apiKeyContainer.visibility = View.VISIBLE
                binding.toggleAuthMode.text = getString(R.string.use_credentials)
                binding.loginButton.text = getString(R.string.login_button)
            }

            AuthMode.PASSWORD -> {
                binding.credentialsContainer.visibility = View.VISIBLE
                binding.apiKeyContainer.visibility = View.GONE
                binding.toggleAuthMode.text = getString(R.string.use_sso)
                binding.loginButton.text = getString(R.string.login_button)
            }

            AuthMode.SSO -> {
                binding.credentialsContainer.visibility = View.GONE
                binding.apiKeyContainer.visibility = View.GONE
                binding.toggleAuthMode.text = getString(R.string.use_api_key)
                binding.loginButton.text = getString(R.string.login_button_sso)
            }
        }
    }

    private fun updateUiState() {
        if (ApiClient.isLoggedIn) {
            binding.loginForm.visibility = View.GONE
            binding.connectedContainer.visibility = View.VISIBLE
            binding.lanUrlInput.setText(ApiClient.lanUrl)
            binding.lanUrlLayout.error = null
            binding.connectedText.text = getString(R.string.connected_as, ApiClient.accountName ?: ApiClient.serverUrl)
        } else {
            binding.loginForm.visibility = View.VISIBLE
            binding.connectedContainer.visibility = View.GONE
        }
        updateCertificateButton(ApiClient.certificateAlias)
        binding.errorText.visibility = View.GONE
    }

    private fun updateCertificateButton(alias: String?) {
        binding.certificateButton.text =
            if (alias == null) {
                getString(R.string.certificate_button)
            } else {
                getString(R.string.certificate_selected, alias)
            }
    }

    private fun selectCertificate() {
        KeyChain.choosePrivateKeyAlias(
            this,
            { alias ->
                if (alias != null) {
                    ApiClient.certificateAlias = alias
                    runOnUiThread { updateCertificateButton(alias) }
                }
            },
            null,
            null,
            binding.serverUrlInput.text?.toString()?.trim()?.let { Uri.parse(it).host },
            -1,
            ApiClient.certificateAlias,
        )
    }

    private fun performLogin() {
        val serverUrl = binding.serverUrlInput.text?.toString()?.trim() ?: ""
        if (serverUrl.isBlank()) {
            showError(getString(R.string.server_url_required))
            return
        }
        setLoading(true)

        if (authMode == AuthMode.SSO) {
            startSsoFlow(serverUrl)
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                if (!ApiClient.hasUsableCertificate()) {
                    Result.failure(Exception(getString(R.string.invalid_certificate)))
                } else if (authMode == AuthMode.API_KEY) {
                    val apiKey = binding.apiKeyInput.text?.toString()?.trim() ?: ""
                    ApiClient.loginWithApiKey(serverUrl, apiKey)
                } else {
                    val email = binding.emailInput.text?.toString()?.trim() ?: ""
                    val password = binding.passwordInput.text?.toString() ?: ""
                    ApiClient.loginWithCredentials(serverUrl, email, password)
                }
            }

            setLoading(false)

            result.fold(
                onSuccess = { updateUiState() },
                onFailure = { e -> showError(getString(R.string.login_error, e.message)) }
            )
        }
    }

    private fun saveLanUrl() {
        val url = binding.lanUrlInput.text.toString().trim()
        binding.lanUrlLayout.error = null
        if (url.isEmpty()) {
            ApiClient.clearLanUrl()
            Toast.makeText(this, R.string.lan_url_removed, Toast.LENGTH_SHORT).show()
            return
        }
        val base = apiBase(url)
        if (base == null || base == ApiClient.serverUrl?.let(::apiBase)) {
            binding.lanUrlLayout.error = getString(R.string.lan_url_invalid)
            return
        }

        lifecycleScope.launch {
            binding.saveLanUrl.isEnabled = false
            binding.lanUrlLayout.isEnabled = false
            binding.logoutButton.isEnabled = false
            binding.saveLanUrl.setText(R.string.checking_lan_url)
            val versionId = withContext(Dispatchers.IO) { ApiClient.fetchServerVersionId() }
            if (versionId == null) {
                binding.lanUrlLayout.error = getString(R.string.lan_primary_error)
            } else {
                ApiClient.saveLanUrl(url, versionId)
                val available = withContext(Dispatchers.IO) { ApiClient.prefersLan() }
                val status = if (available) R.string.lan_url_saved else R.string.lan_url_unavailable
                Toast.makeText(this@LoginActivity, status, Toast.LENGTH_LONG).show()
            }
            binding.saveLanUrl.setText(R.string.save_lan_url)
            binding.saveLanUrl.isEnabled = true
            binding.lanUrlLayout.isEnabled = true
            binding.logoutButton.isEnabled = true
        }
    }

    private fun performLogout() {
        ApiClient.logout()
        updateUiState()
    }

    private fun setLoading(loading: Boolean) {
        binding.loginButton.isEnabled = !loading
        binding.progress.visibility = if (loading) View.VISIBLE else View.GONE
        binding.errorText.visibility = View.GONE
    }

    private fun showError(message: String) {
        binding.errorText.text = message
        binding.errorText.visibility = View.VISIBLE
    }

    private fun hasMediaPermissions(): Boolean =
        MEDIA_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun updateMediaPermissionUi() {
        val granted = hasMediaPermissions()
        binding.mediaPermissionButton.isEnabled = !granted
        binding.mediaPermissionStatus.text = getString(
            if (granted) R.string.media_permission_granted else R.string.media_permission_not_granted
        )
        binding.mediaPermissionStatus.setTextColor(
            getColor(
                if (granted) android.R.color.holo_green_dark
                else com.google.android.material.R.color.design_default_color_error
            )
        )
    }

    private fun requestMediaPermissions() {
        val needed = MEDIA_PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            mediaPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ADB command", text))
        Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
    }

    private fun startSsoFlow(serverUrl: String) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                if (!ApiClient.hasUsableCertificate()) {
                    Result.failure(Exception(getString(R.string.invalid_certificate)))
                } else {
                    ApiClient.startOAuthLogin(serverUrl)
                }
            }
            setLoading(false)
            result.onSuccess { authUrl ->
                try {
                    CustomTabsIntent.Builder().build().launchUrl(this@LoginActivity, authUrl.toUri())
                } catch (e: ActivityNotFoundException) {
                    showError(getString(R.string.login_error, e.message))
                }
            }.onFailure { e -> showError(getString(R.string.login_error, e.message)) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOAuthCallback(intent)
    }

    private fun handleOAuthCallback(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || data.scheme != "app.immich") return
        // Clear the callback so a later resume or recreation does not replay the one-time code.
        setIntent(Intent(this, LoginActivity::class.java))
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { ApiClient.finishOAuthLogin(data.toString()) }
            setLoading(false)
            result.onSuccess { updateUiState() }
                .onFailure { e -> showError(getString(R.string.login_error, e.message)) }
        }
    }

    private fun withRebootNote(text: String): String =
        if (CloudProviderCommand.needsReboot) "$text ${getString(R.string.reboot_after_change)}" else text
}
