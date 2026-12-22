package com.verifyblind.mobile

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import com.verifyblind.mobile.api.*
import com.verifyblind.mobile.camera.CameraManager
import com.verifyblind.mobile.crypto.CryptoUtils
import com.verifyblind.mobile.databinding.ActivityMainBinding
import com.verifyblind.mobile.nfc.AgePolicy
import com.verifyblind.mobile.nfc.DocumentSupport
import com.verifyblind.mobile.nfc.PassportReader
import com.verifyblind.mobile.ui.BiometricConsentBottomSheet
import com.verifyblind.mobile.ui.ConsentBottomSheet
import com.verifyblind.mobile.util.AppLog
import com.verifyblind.mobile.util.BiometricHelper
import com.verifyblind.mobile.viewmodel.MainViewModel
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import com.verifyblind.mobile.fcm.VBMessagingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * MainActivity — Yalnızca UI binding, lifecycle ve navigation.
 *
 * İş mantığı → MainViewModel
 * Kamera yönetimi → CameraManager
 * Partner onayı → ConsentBottomSheet
 */
class MainActivity : BaseActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var viewModel: MainViewModel
    private lateinit var cameraManager: CameraManager
    private var nfcAdapter: NfcAdapter? = null
    private lateinit var navController: NavController
    private lateinit var historyRepository: com.verifyblind.mobile.data.HistoryRepository
    private lateinit var cameraExecutor: ExecutorService

    // Biometric auth UI state (kept in Activity — pure UI concern)
    private var isAuthenticated = false

    private var nfcRetryCount = 0

    // Current card-add stepper step (1=Hazırlık, 2=MRZ, 3=NFC, 4=Yüz)
    private var currentAddCardStep = 0

    /// Bu denemede ulaşılan EN İLERİ adım. Kullanıcı adım adım geri çıkarsa bile "nerede bıraktı"
    /// sorusunun cevabı ulaştığı en ileri noktadır; anlık adım geri sarıldığı için yanıltır.
    private var furthestFlowStep: com.verifyblind.mobile.util.FlowFeedbackPrompt.FlowStep? = null

    /// Bu kart ekleme denemesinde kullanıcı bir HATA gördü mü? Geri bildirim yalnız hata sonrası
    /// teklif edilir — telefonu çaldığı için çıkana destek kutusu göstermek gereksiz gürültüdür.
    /// iOS'ta tüm hatalar tek `fail()` yolundan `.failed` ekranına düştüğü için orada karşılığı
    /// doğrudan o ekrandır; Android'de hatalar dağınık olduğundan bayrakla izlenir.
    private var hadErrorInFlow = false

    /// Bozuk çip imzası yüzünden kaç kez yeniden okutma istendi (bkz. ChipSignatureCheck).
    private var chipRetryCount = 0
    /// Bu sayıdan sonra karar SUNUCUYA bırakılır — istemci kontrolü kullanıcıyı kilitlememeli.
    private val MAX_CHIP_SIGNATURE_RETRIES = 3

    // NFC pulse animators
    private var nfcPulseAnimSet: android.animation.AnimatorSet? = null

    // NFC progress animation job (20→90 over ~10s while reading)
    private var nfcProgressJob: kotlinx.coroutines.Job? = null

    // Sessiz tekrar bekçisi: okuma koptuktan sonra etiket yeniden bulunmazsa (kart kaldırıldı,
    // alan geri gelmedi) kullanıcı "kart aranıyor" ekranında asılı kalmasın diye hatayı açar.
    private var nfcRetryWatchdogJob: kotlinx.coroutines.Job? = null

    // Demo mode: auto-inject job for MRZ screen (2s delay)
    private var demoMrzJob: kotlinx.coroutines.Job? = null

    // Demo mode: Hazırlık ekranında KVKK onayını otomatik işaretleyip 3sn sonra "Başla"ya basar.
    private var demoConsentJob: kotlinx.coroutines.Job? = null

    /**
     * En son açılan canlılık ekranının intent'i — enclave biyometrik reddinde AYNI ekranı
     * yeniden açmak için.
     *
     * ⚠️ Neden intent saklanıyor da akış baştan kurulmuyor: MRZ ve çip okuması GEÇERLİ. Enclave
     * "yüz kartla eşleşmedi" dediğinde düzeltilmesi gereken şey kareye ait (ışık, gözlük, açı);
     * kullanıcıyı kartını yeniden okutmaya zorlamak, düzeltmesi kolay bir sorunu vazgeçme
     * sebebine çevirirdi.
     */
    private var lastLivenessIntent: Intent? = null

    /**
     * Canlılık testini yeniden başlatır (enclave biyometrik reddi sonrası).
     *
     * Rıza ekranı TEKRAR GÖSTERİLMEZ: kullanıcı biyometrik rızayı bu akışta zaten verdi ve
     * aynı akış içinde ikinci kez sormak onay değil, sürtünme olurdu.
     */
    private fun relaunchLiveness() {
        val intent = lastLivenessIntent
        if (intent == null) {
            // Intent elde yoksa yeniden deneyecek bir şey yok — akışı normal şekilde kapat.
            offerFeedbackThenFinish()
            return
        }
        // Önceki denemenin aday kareleri temizlenir: yeni turda yeniden üretilecekler ve
        // eskisini taşımak, ölçüm satırını yanlış kareye bağlardı.
        viewModel.approvedSelfiePath = null
        viewModel.approvedCropPath = null
        viewModel.candidateMetrics.clear()
        livenessLauncher.launch(intent)
    }

    private val livenessLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            viewModel.userSelfiePath = result.data?.getStringExtra("user_selfie")
            viewModel.antiSpoofCropPath = result.data?.getStringExtra("antispoof_crop")
            viewModel.antiSpoofCrop40Path = result.data?.getStringExtra("antispoof_crop40")
            viewModel.antiSpoofScale27 = result.data?.getFloatExtra("antispoof_scale27", 0f) ?: 0f
            viewModel.antiSpoofScale40 = result.data?.getFloatExtra("antispoof_scale40", 0f) ?: 0f
            viewModel.chipAlignedPath = result.data?.getStringExtra("chip_aligned")
            viewModel.livenessDiagnostics = result.data?.getStringExtra("liveness_diag")
            // 2. aday: enclave'in canlılık sırasında onayladığı kare (varsa). 1. adayla AYNI
            // kareyse MainViewModel tek fotoğraf gönderir.
            viewModel.approvedSelfiePath = result.data?.getStringExtra("approved_selfie")
            viewModel.approvedCropPath = result.data?.getStringExtra("approved_crop")
            // Aday kare ölçüleri, canlılık ekranında ÖLÇÜLDÜĞÜ hâliyle taşınır: submit anında
            // yeniden ölçülemezler (kamera kapalı) ve iki aday farklı karelerdir.
            viewModel.candidateMetrics.clear()
            val gson = com.google.gson.Gson()
            // Ölçü ve KAYNAK KARE numarası birlikte taşınır: final satırı ile onu üreten
            // streaming satırını ancak bu numara birleştirir (iki aday farklı karelerken
            // skorları elle eşleştirmek çalışmaz).
            listOf(
                "best_frame_metrics" to "best_source_seq",
                "approved_frame_metrics" to "approved_source_seq",
            ).forEach { (metricsKey, seqKey) ->
                result.data?.getStringExtra(metricsKey)?.let { json ->
                    runCatching {
                        gson.fromJson(json, com.verifyblind.mobile.api.DeviceFrameMetrics::class.java)
                    }.getOrNull()?.let { metrics ->
                        val seq = result.data?.getIntExtra(seqKey, -1) ?: -1
                        viewModel.candidateMetrics.add(
                            if (seq >= 0) metrics.copy(sourceSeq = seq) else metrics)
                    }
                }
            }
            // Olay dizisi kanıtı — kareler düz listede, adım ve tür paralel dizilerde.
            viewModel.evFramePaths = result.data?.getStringArrayExtra("ev_frames")?.toList() ?: emptyList()
            viewModel.evFrameSteps = result.data?.getIntArrayExtra("ev_frame_steps")?.toList() ?: emptyList()
            viewModel.evFrameKinds = result.data?.getIntArrayExtra("ev_frame_kinds")?.toList() ?: emptyList()
            viewModel.evAttempts = result.data?.getIntArrayExtra("ev_attempts")?.toList() ?: emptyList()
            viewModel.evElapsedMs = result.data?.getIntExtra("ev_elapsed_ms", -1)?.takeIf { it >= 0 }
            viewModel.evResets = result.data?.getIntExtra("ev_resets", -1)?.takeIf { it >= 0 }
            viewModel.evWrongEvents = result.data?.getIntExtra("ev_wrong_events", -1)?.takeIf { it >= 0 }
            viewModel.evTrackingChanges = result.data?.getIntExtra("ev_tracking_changes", -1)?.takeIf { it >= 0 }
            viewModel.evTrace = result.data?.getStringExtra("ev_trace")

            updateStepperState(4)
            com.verifyblind.mobile.util.FlowTelemetry.reached(com.verifyblind.mobile.util.FlowTelemetry.STEP_LIVENESS, viewModel.handshakeNonce)

            if (viewModel.isDemoMode) {
                showProcessingScreen(getString(R.string.creating_identity))
                lifecycleScope.launch(Dispatchers.IO) {
                    viewModel.completeDemoRegistration(this@MainActivity)
                }
            } else if (viewModel.pendingPassportData != null) {
                showProcessingScreen(getString(R.string.creating_identity))
                lifecycleScope.launch(Dispatchers.IO) {
                    viewModel.finalizeRegistration(
                        this@MainActivity,
                        viewModel.pendingPassportData!!
                    ) { status ->
                        withContext(Dispatchers.Main) { binding.tvProcessingTitle.text = status }
                    }
                }
            } else {
                toast(getString(R.string.err_passport_data_lost))
            }
        } else {
            // Canlılık ekranından vazgeçme — insanların en çok bıraktığı nokta. Buradan sessizce
            // çıkmak, öğrenmek istediğimiz vakayı kaçırmak demekti.
            // Başarısız denemeden kalan kare (varsa) burada devralınır: geri bildirim kutusu
            // "fotoğrafı ekle" kutucuğunu ancak elde kare varsa gösteriyor.
            viewModel.userSelfiePath = result.data?.getStringExtra("user_selfie")
            // Çip kırpımı ve kare ölçüleri de devralınır: geri bildirim kutusu ikinci rıza
            // kutusunu ancak elde kırpım varsa gösteriyor, ölçüler ise mesajın sonuna ekleniyor.
            viewModel.chipAlignedPath = result.data?.getStringExtra("chip_aligned")
            viewModel.livenessDiagnostics = result.data?.getStringExtra("liveness_diag")
            // Canlılık düştükten sonra vazgeçen kişi sıradan bir vazgeçen değil: bir hatayla
            // karşılaştı. Kutunun metni buna göre seçilir (iOS `livenessDidFail` paritesi).
            if (result.data?.getBooleanExtra("liveness_failed", false) == true) hadErrorInFlow = true
            binding.tvStatus.text = getString(R.string.flow_cancelled)
            viewModel.isNfcOperationActive = false
            // Huni "canlılıkta kaç kişi pes etti"yi ancak buradan öğrenir. Gerçek bir hata zaten
            // düştüyse livenessFailed bir kez gönderilmiş olur ve o daha bilgilendirici sebeptir
            // (gönderim akış başına tek sefer — ilk sebep kazanır). iOS `onLivenessCancel` paritesi.
            com.verifyblind.mobile.util.FlowTelemetry.livenessFailed("cancelled", viewModel.handshakeNonce)
            offerFeedbackThenFinish { updateUiState() }
        }
    }

    // ──────────────────────── Lifecycle ────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { android.util.Log.d("FCM_TOKEN", "token: $it") }
                .addOnFailureListener { AppLog.warning("FCM token alınamadı: ${it.javaClass.simpleName} - ${it.message}", "FCM_TOKEN", it) }
        } catch (e: Exception) {
            AppLog.warning("Firebase başlatılamadı: ${e.javaClass.simpleName} - ${e.message}", "FCM_TOKEN", e)
        }

        // Edge-to-edge drawing (decorFitsSystemWindows=false) enabled via enableEdgeToEdge() above.
        applyGlobalSystemBarInsets()

        // Varsayılan: açık zemin → koyu ikonlar. Durum çubuğu bundan sonra ekran başına
        // syncStatusBarIcons() ile ayarlanır; navigasyon çubuğu her ekranda kök arka planın
        // (sv_background) üzerinde kaldığı için sabit bırakılıyor.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        // Bildirim kanalı (Android 8+). İzin BURADA istenmez — wallet'taki soft-ask banner
        // tetikler (bağlamlı izin = yüksek kabul, kaza tap yok). FCM token zaten
        // performHandshake'te koşulsuz gönderilir; izin yalnızca bildirimin GÖSTERİLMESİNİ
        // kontrol eder, token kaydını değil.
        setupNotifications()

        // ViewModel
        viewModel = ViewModelProvider(this)[MainViewModel::class.java]

        // Camera
        cameraExecutor = Executors.newSingleThreadExecutor()
        cameraManager = CameraManager(this, binding, cameraExecutor)

        // Navigation
        val navHostFragment = supportFragmentManager.findFragmentById(R.id.main_nav_host) as? NavHostFragment
        if (navHostFragment != null) {
            navController = navHostFragment.navController
            navController.addOnDestinationChangedListener { _, destination, _ ->
                updateVisibility(destination.id)
            }
        } else {
            AppLog.error("onCreate: NavHostFragment bulunamadı", "VerifyBlind")
        }

        // Initial state
        binding.viewFlipper.visibility = android.view.View.GONE
        binding.mainNavHost.visibility = android.view.View.VISIBLE

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        setupListeners()

        // Geri tuşu: setContentView'dan sonra kaydedilir ki NavHostFragment'ın
        // callback'inden sonra sıraya girsin ve akış içindeyken önceliği bu alsın.
        onBackPressedDispatcher.addCallback(this, flowBackCallback)

        // Init History
        val db = com.verifyblind.mobile.data.AppDatabase.getDatabase(this)
        historyRepository = com.verifyblind.mobile.data.HistoryRepository(db.historyDao())

        // Init Partner Manager
        com.verifyblind.mobile.data.PartnerManager.init(this)

        // UI Listener for Unlock Button
        binding.btnUnlock.setOnClickListener { checkBiometricLogin() }

        // DEBUG: Check Wallet State on Startup
        val prefs = getSharedPreferences("VerifyBlind_Prefs", Context.MODE_PRIVATE)
        Log.i("VerifyBlind_Debug", "MainActivity onCreate: Wallet State [HasTicket=${prefs.contains("ticket")}, HasKey=${prefs.contains("userPubKey")}]")

        // Background Handshake
        lifecycleScope.launch {
            viewModel.performHandshake(this@MainActivity)
        }

        // Observe ViewModel events
        observeViewModel()

        // Handle possible Deep Link intent
        handleIntent(intent)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Sonuç ne olursa olsun wallet'a haber ver → soft-ask banner tazelenir
        // (izin verildiyse veya prompt gösterildiyse gizlenir).
        supportFragmentManager.setFragmentResult("wallet_update", Bundle.EMPTY)
    }

    /** Bildirim kanalını oluşturur — UI göstermez, onCreate'te güvenle çağrılabilir. */
    private fun setupNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                VBMessagingService.CHANNEL_ID,
                getString(R.string.fcm_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = getString(R.string.fcm_channel_desc) }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    /**
     * Wallet'taki soft-ask banner "İzin Ver"e basınca çağrılır → sistem POST_NOTIFICATIONS
     * prompt'unu tetikler (Android 13+). Snooze/"prompt gösterildi" durumu WalletFragment'ta
     * tutulur. Android <13'te runtime izin yoktur; banner zaten gösterilmez.
     */
    fun launchNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.checkAppUpdate()
        checkBiometricLogin()
        // NFC foreground dispatch SADECE kart-ekle akışının NFC okutma ekranı açıkken etkin.
        // Aksi halde cüzdan ana ekranında karta dokunmak hiçbir şey yapmamalı (kazara
        // liveness/kayıt başlatmamalı). Ekrana arka plandan dönüldüğünde durumu yansıtır.
        if (isNfcScanScreenActive) {
            enableNfcForegroundDispatch()
        }
        // Ayrı bir Activity'den (Liveness, ayarlar, izin ekranı) dönüldüğünde de o an
        // ekranda duran yüzeye göre yeniden ayarlanır.
        syncStatusBarIcons()
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableForegroundDispatch(this)
    }

    override fun onStop() {
        super.onStop()
        // Bulut OAuth ekranı da uygulamayı arka plana düşürür; o akışta oturumu kapatmak,
        // hesap seçiminden dönen kullanıcıyı yedeğinin ortasında kilit ekranına atıyordu.
        if (!viewModel.isNfcOperationActive &&
            !viewModel.isCryptoOperationActive &&
            !viewModel.isCloudOperationActive
        ) {
            isAuthenticated = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    /**
     * Geri tuşu. `onBackPressed()` override'ı DEĞİL, bilerek [OnBackPressedCallback].
     *
     * Neden: `onBackPressed()` kullanımdan kaldırıldı ve predictive back etkinken
     * (targetSdk 36) sistem onu HİÇ ÇAĞIRMIYOR. Override'lı sürümde geri tuşu
     * doğrudan activity'yi kapatıyordu; yani kart ekleme akışında geri tuşuna basan
     * kullanıcı uygulamadan atılıyor, login akışında ise aşağıdaki nonce iptali
     * hiç çalışmıyordu — partner "lütfen bekleyiniz"de asılı kalıyordu.
     * (LegalTermsActivity zaten bu API'yi kullandığı için orada geri doğru çalışıyordu.)
     *
     * Öncelik: bu callback [setContentView]'dan SONRA kaydediliyor, dolayısıyla
     * NavHostFragment'ın kendi callback'inden sonra eklenmiş oluyor ve önce bu çalışıyor.
     * Akış dışındaysak kendimizi devre dışı bırakıp geri tuşunu yeniden dağıtıyoruz;
     * böylece fragment geri yığını ve varsayılan davranış bozulmadan işliyor.
     */
    private val flowBackCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val isFlipperVisible = binding.viewFlipper.visibility == android.view.View.VISIBLE
            when {
                isFlipperVisible && currentAddCardStep > 0 -> binding.btnStepperBack.performClick()

                isFlipperVisible -> {
                    // Login/QR/işlem ekranından geri: kamerayı durdur ve akışı sonlandır — aktif
                    // login nonce'u iptal edilir (partner "lütfen bekleyiniz"de kalmasın),
                    // deeplink'se partnere geri dönülür.
                    cameraManager.stopCamera()
                    finishDeepLinkFlowOrUpdateUi()
                }

                else -> {
                    // Akış dışında: bu callback devre dışı bırakılıp geri tuşu yeniden
                    // dağıtılır ki NavHost ya da sistem varsayılanı devralsın.
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        }
    }

    // ──────────────────────── ViewModel Observer ────────────────────────

    private fun observeViewModel() {
        viewModel.uiEvent.observe(this) { event ->
            if (event == null) return@observe
            viewModel.onEventConsumed()

            when (event) {
                is MainViewModel.UiEvent.Toast -> toast(event.message)

                is MainViewModel.UiEvent.ShowMessage -> showMessage(event.title, event.message)

                is MainViewModel.UiEvent.ShowMessageAndFinish -> {
                    // Akış burada biter ve geri bildirim teklif edilmez: yüz/çip görüntüleri silinir.
                    com.verifyblind.mobile.util.FlowImageFiles.deleteAll(this)
                    attestationDialog?.dismiss()
                    showMessage(event.title, event.message) { finishDeepLinkFlowOrUpdateUi(event.isDeepLink) }
                }

                is MainViewModel.UiEvent.CriticalError -> {
                    if (attestationDialog?.isShowing != true) showAttestationDialog(event.title, event.message)
                }

                is MainViewModel.UiEvent.ForceUpdate -> showForceUpdateDialog(event.storeUrl)

                // Hukuki metinler güncellendi: kapı yeniden gösterilir. Ekran kabul alınmadan
                // kapanmaz; kullanıcı reddederse uygulamadan çıkar.
                is MainViewModel.UiEvent.LegalTermsUpdated -> {
                    startActivity(LegalTermsActivity.intent(this, event.requiredVersion, isUpdate = true))
                    finish()
                }

                is MainViewModel.UiEvent.ShowConsentDialog -> {
                    updateUiState()
                    val sheet = ConsentBottomSheet().apply {
                        info = event.info
                        logo = event.logo
                        onApprove = {
                            showProcessingScreen(getString(R.string.processing), qrMode = true)
                            lifecycleScope.launch(Dispatchers.IO) {
                                viewModel.performLoginWithQr(
                                    this@MainActivity,
                                    event.nonce,
                                    event.pkHash,
                                    event.info.name,
                                    event.fromDeepLink,
                                    historyRepository,
                                    event.info.partnerId,
                                    event.info.scopes
                                )
                            }
                        }
                        onReject = {
                            lifecycleScope.launch(Dispatchers.IO) {
                                viewModel.cancelQrNonce(event.nonce)
                            }
                            finishDeepLinkFlowOrUpdateUi(event.fromDeepLink)
                        }
                    }
                    sheet.show(supportFragmentManager, ConsentBottomSheet.TAG)
                }

                is MainViewModel.UiEvent.RequestBiometricDecrypt -> {
                    handleBiometricDecrypt(event)
                }

                is MainViewModel.UiEvent.UpdateProcessingStatus -> {
                    binding.tvProcessingTitle.text = event.status
                }

                is MainViewModel.UiEvent.ConfigLoaded -> {
                    supportFragmentManager.setFragmentResult("wallet_update", Bundle())
                }

                is MainViewModel.UiEvent.RegistrationSuccess -> {
                    isAuthenticated = true
                    furthestFlowStep = null
                    // Çip fotoğrafının önbellekteki kopyaları silinir; fotoğraf yalnız şifreli
                    // bilette kalır (biyometrik rıza metni).
                    com.verifyblind.mobile.util.FlowImageFiles.deleteAll(this)
                    // Ayrı başarı ekranı yok: bekleyen site isteği varsa doğrudan onaya, yoksa cüzdana.
                    val pending = viewModel.pendingRequest
                    if (pending != null) {
                        viewModel.pendingRequest = null
                        updateStepperState(0)
                        showProcessingScreen(getString(R.string.please_wait), qrMode = true)
                        viewModel.fetchPartnerInfo(this, pending.nonce, pending.pkHash, pending.fromDeepLink)
                    } else {
                        updateUiState()
                        toast(getString(R.string.card_added_toast))
                    }
                }

                is MainViewModel.UiEvent.AddCardForRequest -> {
                    toast(getString(R.string.add_card_for_request))
                    updateUiState()
                    startAddCardFlow()
                }

                is MainViewModel.UiEvent.RegistrationFailed -> {
                    hadErrorInFlow = true
                    binding.tvStatus.text = getString(R.string.registration_failed_status)
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.registration_rejected_title))
                        .setMessage(event.error)
                        .setPositiveButton(getString(R.string.common_ok)) { _, _ -> offerFeedbackThenFinish() }
                        .setOnCancelListener { offerFeedbackThenFinish() }
                        .show()
                }

                is MainViewModel.UiEvent.LivenessRetryRequired -> {
                    // Enclave yüzü kartla eşleştiremedi. Kullanıcı CANLILIK TESTİNİN BAŞINA
                    // döner — kayıt akışının başına DEĞİL: MRZ ve çip okuması geçerli, düzeltmesi
                    // gereken tek şey kareye ait (ışık, gözlük, açı). Yeniden okutma zorunluluğu
                    // vazgeçmenin en büyük sebeplerinden biriydi.
                    hadErrorInFlow = true
                    binding.tvStatus.text = getString(R.string.registration_failed_status)
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.registration_rejected_title))
                        .setMessage(event.error)
                        .setPositiveButton(getString(R.string.btn_retry)) { _, _ -> relaunchLiveness() }
                        .setNegativeButton(getString(R.string.btn_cancel)) { _, _ -> offerFeedbackThenFinish() }
                        .setOnCancelListener { offerFeedbackThenFinish() }
                        .show()
                }

                is MainViewModel.UiEvent.LoginSuccess -> {
                    binding.tvStatus.text = getString(R.string.login_success_status)
                    // Başarı: ayrı "Başarılı" ekranı yok — toast + (deeplink'te) partner uygulamasına geri dön/kapat.
                    finishDeepLinkFlowOrUpdateUi(event.fromDeepLink, "success")
                    toast(getString(R.string.identity_verified))
                }

                is MainViewModel.UiEvent.LoginKeystoreError -> {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.security_error_title))
                        .setMessage(getString(R.string.keystore_error_message))
                        .setPositiveButton(getString(R.string.btn_delete)) { _, _ ->
                            com.verifyblind.mobile.util.SecureStore.clear(this)
                            getSharedPreferences("VerifyBlind_Prefs", MODE_PRIVATE).edit().clear().apply()
                            viewModel.clearTicket()
                            try { CryptoUtils.deleteKey() } catch (ex: Exception) {}
                            toast(getString(R.string.card_data_cleared))
                            finishDeepLinkFlowOrUpdateUi(event.fromDeepLink)
                        }
                        .setNegativeButton(getString(R.string.btn_cancel)) { _, _ -> finishDeepLinkFlowOrUpdateUi(event.fromDeepLink) }
                        .setCancelable(false)
                        .show()
                }

                is MainViewModel.UiEvent.TicketRevoked -> {
                    // Ticket sunucu tarafında iptal edildi; viewModel yerel kaydı zaten temizledi.
                    // Kullanıcıya bilgi ver ve kayıtsız (kimlik ekleme) durumuna dön.
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.ticket_revoked_title))
                        .setMessage(event.message)
                        .setPositiveButton(getString(R.string.common_ok)) { _, _ ->
                            toast(getString(R.string.card_data_cleared))
                            finishDeepLinkFlowOrUpdateUi(event.fromDeepLink)
                        }
                        .setCancelable(false)
                        .show()
                }
            }
        }
    }

    // ──────────────────────── Biometric Decrypt Bridge ────────────────────────

    private fun handleBiometricDecrypt(event: MainViewModel.UiEvent.RequestBiometricDecrypt) {
        binding.tvStatus.text = getString(R.string.authenticating)

        lifecycleScope.launch {
            try {
                when (event.flow) {
                    "register" -> {
                        val aesKeyDec = useUserKey {
                            CryptoUtils.rsaDecryptWithCipher(CryptoUtils.getCipherForDecrypt(), event.cipherText)
                        }
                        withContext(Dispatchers.IO) {
                            viewModel.completeRegistration(
                                this@MainActivity,
                                aesKeyDec,
                                event.hybridObj,
                                historyRepository
                            )
                        }
                    }
                    "login" -> {
                        val loginCtx = event.loginContext!!
                        // Holder-of-key (Y-4): ticket decrypt ve login imzası aynı anda. Eski (V6) anahtarda
                        // tek istem, yeni anahtarda istem yok.
                        val sigTs = System.currentTimeMillis() / 1000
                        val hokMessage = "VBLOK1|${loginCtx.nonce}|${loginCtx.pkHash ?: ""}|$sigTs"
                        val (aesKeyDec, userSig) = useUserKey {
                            val key = CryptoUtils.rsaDecryptWithCipher(CryptoUtils.getCipherForDecrypt(), event.cipherText)
                            val sig = CryptoUtils.signWithSignature(CryptoUtils.getSignatureForSign(), hokMessage)
                            Pair(key, sig)
                        }

                        // CANLI YÜZ ADIMI. Telefondaki bilet kartın gerçekliğini kanıtlar, telefonu
                        // TUTAN kişiyi değil; o kanıt burada, her doğrulamada alınır.
                        //
                        // Karar biletin kendi FaceRefJpegB64 alanına bakar (enclave'in kuralının
                        // aynısı); demo biletlerin referansı yapısal olarak boş olduğu için demo
                        // akışı kamerayı hiç görmez ve UI test pilotu çalışmaya devam eder.
                        val plainTicketJson = withContext(Dispatchers.IO) {
                            viewModel.decryptTicket(aesKeyDec, event.hybridObj)
                        }
                        // Yüz eşleşmezse sunucu aynı QR'ı açar: kişi yeniden dener (en çok 3 gönderim).
                        while (true) {
                            var faceProof: com.verifyblind.mobile.api.LoginFaceProof? = null
                            if (viewModel.ticketNeedsLiveFace(plainTicketJson)) {
                                faceProof = captureLoginFace(viewModel.ticketFaceRef(plainTicketJson), loginCtx.nonce)
                                if (faceProof == null) {
                                    // Kare/hareket alınamadı ya da kullanıcı vazgeçti → giriş GÖNDERİLMEZ.
                                    // Fail-closed: "alamadık" asla "geçti" değildir. Nonce iptal edilir ki
                                    // partner "lütfen bekleyiniz" ekranında asılı kalmasın.
                                    withContext(Dispatchers.IO) { viewModel.cancelQrNonce(loginCtx.nonce) }
                                    if (lastLoginFaceFailReason == LOGIN_FACE_NO_CAMERA_PERMISSION) {
                                        showMessage(
                                            getString(R.string.liveness_camera_permission_title),
                                            getString(R.string.liveness_camera_permission_body),
                                            actionLabel = getString(R.string.btn_go_to_settings),
                                            onAction = { finishDeepLinkFlowOrUpdateUi(loginCtx.fromDeepLink); openAppSettings() },
                                            onDismiss = { finishDeepLinkFlowOrUpdateUi(loginCtx.fromDeepLink) }
                                        )
                                        return@launch
                                    }
                                    val moveFailed = lastLoginFaceFailReason == LoginFaceActivity.FAIL_REASON_MOVE
                                    showMessage(
                                        getString(R.string.login_face_cancelled_title),
                                        getString(
                                            if (moveFailed) R.string.login_face_move_failed_message
                                            else R.string.login_face_cancelled_message)
                                    ) { finishDeepLinkFlowOrUpdateUi(loginCtx.fromDeepLink) }
                                    return@launch
                                }
                            }

                            val retryMessage = withContext(Dispatchers.IO) {
                                viewModel.completeLogin(
                                    this@MainActivity,
                                    plainTicketJson,
                                    loginCtx,
                                    historyRepository,
                                    userSig,
                                    sigTs,
                                    faceProof
                                )
                            } ?: break
                            if (!askLoginFaceRetry(retryMessage)) {
                                withContext(Dispatchers.IO) { viewModel.cancelQrNonce(loginCtx.nonce) }
                                finishDeepLinkFlowOrUpdateUi(loginCtx.fromDeepLink)
                                return@launch
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                val fromDeepLink = event.loginContext?.fromDeepLink ?: false
                val cancelNonce = event.loginContext?.nonce
                if (cancelNonce != null) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        viewModel.cancelQrNonce(cancelNonce)
                    }
                }
                toast(getString(R.string.operation_cancelled))
                finishDeepLinkFlowOrUpdateUi(fromDeepLink)
            } catch (e: BiometricHelper.BiometricAuthException) {
                // Prompt açıkken kullanıcı/çevre kaynaklı hata. Sentry seviyesi hata KODUNA göre
                // (bkz. BiometricHelper.classify); iptal/zaman aşımı buraya hiç gelmez, onCancel'a gider.
                // Kullanıcıya sistemin İngilizce `errString`'i DEĞİL, yerelleştirilmiş metin gösterilir.
                android.util.Log.w("VerifyBlind", "Biyometrik hata: ${e.systemMessage}")
                // Seviye seçimi tek yerde: AppLog.failure hata kodunu BiometricHelper.classify ile okur.
                AppLog.failure("Biyometrik doğrulama tamamlanamadı", "VerifyBlind", e)
                handleKeyUseFailure(event, e)
            } catch (e: Exception) {
                AppLog.failure("Biyometrik/Keystore hatası", "VerifyBlind", e)
                handleKeyUseFailure(event, e)
            } finally {
                // Akış bu noktada HER durumda bitti (başarı, iptal, hata) → kilidi bastıran
                // bayraklar bırakılmalı. Başarı yolunda completeRegistration kendi finally'sinde
                // zaten sıfırlıyor; buradaki ikinci sıfırlama hata/iptal yollarını kapatır.
                clearFlowLockSuppression()
            }
        }
    }

    /**
     * Anahtar kullanımı (biyometrik prompt + decrypt/imza) başarısız oldu — kullanıcıya mesajı göster
     * ve akışı kapat.
     *
     * **"Kart verisini sil" teklifi YALNIZ kurtarılamaz materyalde çıkar.** Giriş yolu eskiden
     * biyometrik/kripto hatalarının TAMAMINI `LoginKeystoreError` diyaloğuna düşürüyordu; parmağını
     * üç kez yanlış okutup deneme kilidine takılan kullanıcıya "kayıtlı kart verisi okunamıyor,
     * silin" deniyordu — mesaj yanlış, eylem geri alınamaz (parite denetimi 2026-09-03, K-2).
     * Kayıt yolu aynı hatayı zaten yıkıcı olmayan mesajla kapatıyordu; ayrım artık
     * [KeyMaterialError] içinde ve iOS `isUnrecoverableKeyMaterial` ile aynı kuralı uyguluyor.
     *
     * İki yolda da diyalog kapanınca AKIŞ BİTER. Kayıt yolu eskiden yalnız `showMessage` gösteriyordu
     * ve `onDismiss` vermediği için kullanıcı "Kimlik Oluşturuluyor" ekranında ASILI kalıyordu — tek
     * çıkış geri tuşuydu, akış kapanmıyor ve geri bildirim de sorulmuyordu (aynı denetim, O-6).
     */
    private fun handleKeyUseFailure(
        event: MainViewModel.UiEvent.RequestBiometricDecrypt,
        e: Exception
    ) {
        val isLogin = event.flow == "login"
        val fromDeepLink = event.loginContext?.fromDeepLink ?: false

        if (isLogin && com.verifyblind.mobile.crypto.KeyMaterialError.isUnrecoverable(e)) {
            // Cihazdaki anahtar/ticket bir daha açılamaz → tek çıkış yolu gerçekten silmek.
            viewModel.handleLoginKeystoreError(this@MainActivity, fromDeepLink)
            return
        }

        val title: String
        val message: String
        if (e is BiometricHelper.BiometricAuthException) {
            // Sistemin İngilizce `errString`'i DEĞİL, yerelleştirilmiş metin (kayıt yolu paritesi).
            title = getString(R.string.biometric_error_title)
            message = getString(BiometricHelper.userMessageRes(e.errorCode))
        } else if (isLogin) {
            // Girişte "Kayıt Hatası" başlığı yanlış olurdu; completeLogin'in catch'iyle aynı kaynak.
            title = com.verifyblind.mobile.util.ServerErrorMessages.friendlyTitle(this@MainActivity, e)
            message = com.verifyblind.mobile.util.ServerErrorMessages.friendlyMessage(this@MainActivity, e)
        } else {
            title = getString(R.string.registration_error_title)
            message = com.verifyblind.mobile.util.ServerErrorMessages.friendlyMessage(this@MainActivity, e)
        }

        if (isLogin) {
            // Diyalog kapanınca akış kapanır: aktif nonce iptal edilir (partner "lütfen bekleyiniz"de
            // asılı kalmasın), deeplink'se partnere dönülür.
            showMessage(title, message) { finishDeepLinkFlowOrUpdateUi(fromDeepLink) }
        } else {
            // Kullanıcı bir HATA gördü → geri bildirim kutusunun metni buna göre seçilsin.
            hadErrorInFlow = true
            showMessage(title, message) { offerFeedbackThenFinish() }
        }
    }

    /**
     * Akış bitti — uygulama kilidini bastıran bayrakları düşürür.
     *
     * Bayraklar yalnız BAŞARI yolunda sıfırlanıyordu; sunucu reddi, rıza reddi, desteklenmeyen
     * belge, decrypt iptali/hatası gibi çıkışlarda takılı kalıyordu. Takılı bayrak
     * [checkBiometricLogin] ve [onStop] tarafından "işlem sürüyor" diye okunuyor, yani biyometrik
     * kilit süreç ölene kadar bir daha HİÇ gösterilmiyordu — kullanıcı kilidini açık sanıyordu
     * (parite denetimi 2026-09-03, K-1). iOS'ta bastırma akışın kendisine bağlı
     * (`RootView`: `suppressAutoLock = activeFlow != nil`), o yüzden orada sızmıyor.
     *
     * Bulut bayrağı (`isCloudOperationActive`) BURADA sıfırlanmaz: OAuth akışı kart akışından
     * bağımsız ve `BackupFragment`'ın kendi yaşam döngüsüne bağlı (bkz. [setCloudOperationActive]).
     */
    private fun clearFlowLockSuppression() {
        viewModel.isNfcOperationActive = false
        viewModel.isCryptoOperationActive = false
    }

    /**
     * Oturumu doğrulanmış işaretler ve kilit ekranı duruyorsa kaldırır.
     *
     * Kilidi ayrıca kaldırmak gerekiyor: doğrulama, kilit ekranı zaten
     * gösterildikten sonra tamamlanmış olabilir (kayıt akışındaki istem ile
     * uygulama kilidinin istemi arka arkaya gelebiliyor). Yalnızca bayrağı set
     * etmek, ekranda duran kilidi kaldırmaz.
     */
    private fun markAuthenticated() {
        isAuthenticated = true
        runOnUiThread {
            if (binding.layoutAppLock.visibility == android.view.View.VISIBLE) {
                binding.layoutAppLock.visibility = android.view.View.GONE
                binding.mainNavHost.visibility = android.view.View.VISIBLE
                updateUiState()
            }
        }
    }

    /** Yüz eşleşmedi ve QR hâlâ geçerli: kişiye yeniden deneyip denemeyeceği sorulur. */
    private suspend fun askLoginFaceRetry(message: String): Boolean =
        suspendCancellableCoroutine { cont ->
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.login_face_mismatch_title))
                .setMessage(message)
                .setPositiveButton(getString(R.string.btn_retry)) { _, _ -> if (cont.isActive) cont.resume(true) }
                .setNegativeButton(getString(R.string.btn_cancel)) { _, _ -> if (cont.isActive) cont.resume(false) }
                .setOnCancelListener { if (cont.isActive) cont.resume(false) }
                .show()
        }

    /** Kullanıcı anahtarını kullanır: V7 doğrudan, eski V6 anahtar istemle. */
    private suspend fun <T> useUserKey(crypto: () -> T): T =
        if (CryptoUtils.userKeyNeedsPrompt()) authenticateAndUseUserKey(crypto) else crypto()

    // Holder-of-key (Y-4): TEK biyometrik auth (CryptoObject YOK). Başarıda, user key (V5) time-bound
    // olduğundan auth penceresi içinde verilen kripto bloğu (decrypt ve/veya sign) çalıştırılır → tek
    // prompt. CryptoObject kullanılsaydı auth-per-use semantiği gelir, ikinci işlem ikinci prompt isterdi.
    private suspend fun <T> authenticateAndUseUserKey(crypto: () -> T): T = suspendCancellableCoroutine { cont ->
        try {
            BiometricHelper.authenticateForKeyUse(this@MainActivity,
                onSuccess = {
                    // KULLANICI KIMLIGINI BURADA KANITLADI.
                    //
                    // Uygulama kilidiyle AYNI authenticator kümesi geçildi
                    // (BIOMETRIC_STRONG veya cihaz kilidi), dolayısıyla oturum
                    // doğrulanmış sayılır. Bayrak eskiden yalnızca
                    // RegistrationSuccess olayında set ediliyordu; parmak izinin
                    // geçtiği an ile kaydın sunucudan dönüp bittiği an arasında
                    // bir boşluk kalıyordu ve o aralıkta çalışan
                    // checkBiometricLogin() kullanıcıyı, saniyeler önce geçtiği
                    // doğrulamayı yeniden isteyen kilit ekranına atıyordu.
                    markAuthenticated()
                    try {
                        if (cont.isActive) cont.resume(crypto())
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                },
                onCancel = {
                    if (cont.isActive) cont.cancel()
                },
                onError = { code, systemMessage ->
                    if (cont.isActive) {
                        cont.resumeWithException(BiometricHelper.BiometricAuthException(code, systemMessage))
                    }
                }
            )
        } catch (e: Exception) {
            if (cont.isActive) cont.resumeWithException(e)
        }
    }

    // ──────────────────────── System Bar Insets ────────────────────────

    /**
     * Global edge-to-edge inset handling for all screens.
     * - main_nav_host: top+bottom padding so fragments stay within safe area
     * - tvStatus: top padding so status text clears the status bar
     * - layout_app_lock: top+bottom padding for the biometric lock overlay
     */
    private fun applyGlobalSystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())

            // Fragments handle their own insets via android:fitsSystemWindows="true"
            binding.tvStatus.updatePadding(top = bars.top)
            binding.layoutAppLock.updatePadding(top = bars.top, bottom = bars.bottom)
            binding.layoutStepperHeader.updatePadding(top = bars.top)
            binding.viewFlipper.updatePadding(bottom = bars.bottom)

            insets
        }
    }

    /**
     * Durum çubuğu ikon rengini o an EN ÜSTTE duran yüzeye göre ayarlar.
     *
     * Tek sahip burası. Kart-ekleme akışı ViewFlipper'ı NavHost'un ÜZERİNE yalnızca
     * `visibility` ile bindirir; fragment yaşam döngüsü TETİKLENMEZ. Bu yüzden cüzdanın
     * koyu başlığı için ayarlanan beyaz ikonlar akış boyunca asılı kalıyor ve Hazırlık /
     * NFC / İşlem / Başarı ekranlarının beyaz zemininde görünmez oluyordu. (Biyometrik rıza
     * sayfası kendi dialog penceresine sahip olduğu için doğru görünen tek ekrandı.)
     */
    fun syncStatusBarIcons() {
        val lightSurface = when {
            // Uygulama kilidi: koyu degrade, elevation 20dp ile her şeyin üstünde
            binding.layoutAppLock.visibility == android.view.View.VISIBLE -> false
            // Stepper başlığı (sv_surface = beyaz) durum çubuğunun arkasına uzanır — kamera
            // adımında bile üst şerit beyazdır
            binding.layoutStepperHeader.visibility == android.view.View.VISIBLE -> true
            // Stepper'sız akış ekranları: yalnız tam ekran MRZ/QR kamerası (index 2) koyu
            binding.viewFlipper.visibility == android.view.View.VISIBLE ->
                binding.viewFlipper.displayedChild != 2
            // NavHost: yalnızca cüzdanın başlığı koyu, diğer fragment'lar açık zeminli
            else -> !(::navController.isInitialized &&
                navController.currentDestination?.id == R.id.nav_wallet)
        }
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = lightSurface
    }

    // ──────────────────────── UI Listeners ────────────────────────

    private fun setupListeners() {
        binding.btnAddId.setOnClickListener {
            if (viewModel.isHandshakeFailed) showHandshakeErrorWarning { startAddCardFlow() }
            else startAddCardFlow()
        }
        binding.btnScanQr.setOnClickListener { startScanFlow() }
        binding.btnDeleteCard.setOnClickListener { deleteTicket() }
        binding.btnCloseCamera.setOnClickListener {
            cameraManager.stopCamera()
            offerFeedbackThenFinish()
        }
        binding.btnZoom20.setOnClickListener { cameraManager.setZoom(2.0f) }
        binding.tvHowItWorks.setOnClickListener { showHowItWorksDialog() }
        binding.btnCloseNfc.setOnClickListener { offerFeedbackThenFinish { updateUiState() } }
        // "Yeniden Dene" (3 sessiz deneme sonrası hata ekranı) — iOS RegisterViewModel.retryNfc paritesi:
        // sayaç sıfırlanır, ekran kart arama durumuna döner.
        binding.btnNfcRetry.setOnClickListener { showNfcScanningScreen() }

        // Stepper: "Başla" on Hazırlık screen → go to MRZ camera
        binding.btnStartCardAdd.setOnClickListener {
            // Hukuki metin kabulü burada alınır; demo gerçek veri işlemediği için ekran sormaz.
            if (!viewModel.isDemoMode) {
                com.verifyblind.mobile.util.LegalTerms.recordAcceptance(
                    this,
                    com.verifyblind.mobile.util.LegalTerms.requiredVersion(viewModel.serverLegalVersion))
            }
            updateStepperState(2)
            cameraManager.setCameraOverlay(isQr = false)
            checkCameraPermissionAndStart(isQr = false)
        }

        // Stepper: Back button during card-add flow
        binding.btnStepperBack.setOnClickListener {
            // Kart gönderilirken geri yok: istek sunucuda sürüyor, sonuç ekranı kendisi açar.
            if (currentAddCardStep >= 4 && binding.viewFlipper.displayedChild == 4) return@setOnClickListener
            when (currentAddCardStep) {
                1 -> { // Hazırlık → wallet
                    cameraManager.stopCamera()
                    offerFeedbackThenFinish { updateUiState() }
                }
                2 -> { // MRZ → Hazırlık
                    cameraManager.stopCamera()
                    binding.viewFlipper.displayedChild = 5
                    updateStepperState(1)
                }
                3 -> { // NFC → MRZ
                    stopNfcPulseAnimation()
                    cameraManager.setCameraOverlay(isQr = false)
                    binding.viewFlipper.displayedChild = 2
                    updateStepperState(2)
                    checkCameraPermissionAndStart(isQr = false)
                }
                else -> offerFeedbackThenFinish { updateUiState() }
            }
        }

        setupKvkkCardAddSection()
        consumeInstallRequest()
    }

    /** Kurulumdan önce başlatılmış site isteği: kişi kaldığı yerden devam eder (yalnız Android). */
    private fun consumeInstallRequest() {
        if (com.verifyblind.mobile.util.InstallRequest.alreadyRead(this)) return
        val client = com.android.installreferrer.api.InstallReferrerClient.newBuilder(this).build()
        client.startConnection(object : com.android.installreferrer.api.InstallReferrerStateListener {
            override fun onInstallReferrerSetupFinished(responseCode: Int) {
                com.verifyblind.mobile.util.InstallRequest.markRead(this@MainActivity)
                val request = if (responseCode == com.android.installreferrer.api.InstallReferrerClient.InstallReferrerResponse.OK) {
                    runCatching {
                        val details = client.installReferrer
                        com.verifyblind.mobile.util.InstallRequest.parse(
                            details.installReferrer, details.referrerClickTimestampSeconds,
                            System.currentTimeMillis() / 1000)
                    }.getOrNull()
                } else null
                client.endConnection()
                if (request != null) runOnUiThread {
                    viewModel.activeLoginNonce = request.nonce
                    showProcessingScreen(getString(R.string.please_wait), qrMode = true)
                    viewModel.fetchPartnerInfo(this@MainActivity, request.nonce, request.pkHash)
                }
            }

            override fun onInstallReferrerServiceDisconnected() = Unit
        })
    }

    // ──────────────────────── NFC ────────────────────────

    /**
     * Kart-ekle akışının NFC okutma ekranı (Step 3) şu an görünür mü?
     * Yalnızca bu ekran açıkken NFC etiketleri işlenir; aksi halde dokunma yok sayılır.
     */
    private val isNfcScanScreenActive: Boolean
        get() = currentAddCardStep == 3 &&
            binding.viewFlipper.visibility == android.view.View.VISIBLE &&
            binding.viewFlipper.displayedChild == 3

    /** NFC etiketlerini ön plana yönlendirmeyi etkinleştirir. Activity resumed olmalı. */
    private fun enableNfcForegroundDispatch() {
        val intent = Intent(this, javaClass).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_MUTABLE)
        nfcAdapter?.enableForegroundDispatch(this, pendingIntent, null, null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val isNfcIntent = NfcAdapter.ACTION_TECH_DISCOVERED == intent.action ||
            NfcAdapter.ACTION_TAG_DISCOVERED == intent.action
        // NFC etiketi YALNIZCA okutma ekranı (Step 3) açıkken işlenir. Ekran kapalıyken
        // (cüzdan ana ekranı vb.) etiket sessizce yok sayılır — böylece kazara liveness/kayıt
        // ya da MRZ alanları boşken "MRZ verisi yok" hatası tetiklenmez.
        if (isNfcIntent && isNfcScanScreenActive) {
            val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG)
            if (tag != null) {
                // Etiket geri geldi: bekçiyi durdur, önceki denemeden kalan hata durumunu temizle.
                nfcRetryWatchdogJob?.cancel()
                nfcRetryWatchdogJob = null
                resetNfcErrorUi()
                if (viewModel.isHandshakeSuccessful) {
                    binding.tvNfcTitle.text = getString(R.string.nfc_connecting)
                    binding.tvNfcTitle.setTextColor(ContextCompat.getColor(this, R.color.sv_on_surface))
                    binding.pbNfc.progress = 20
                    viewModel.isNfcOperationActive = true
                    handleNfcTag(tag)
                } else {
                    // TTL süresi dolmuş veya hiç handshake yapılmamış
                    binding.tvNfcTitle.text = getString(R.string.nfc_reconnecting)
                    binding.tvNfcTitle.setTextColor(ContextCompat.getColor(this, R.color.sv_on_surface))
                    lifecycleScope.launch {
                        viewModel.ensureHandshake(this@MainActivity)
                        if (viewModel.isHandshakeSuccessful) {
                            trackFlowHandshake()
                            handleNfcTag(tag)
                        } else if (viewModel.lastAttestationFailure != null) {
                            hadErrorInFlow = true
                            showHandshakeErrorWarning(
                                onSuccess = {
                                    binding.tvNfcTitle.text = getString(R.string.nfc_card_searching)
                                    trackFlowHandshake()
                                },
                                onCancel = { offerFeedbackThenFinish { updateUiState() } }
                            )
                        } else {
                            toast(getString(R.string.server_connection_error))
                            binding.tvNfcTitle.text = getString(R.string.connection_error_title)
                        }
                    }
                }
            }
        }
        handleIntent(intent)
    }

    private fun handleNfcTag(tag: Tag) {
        val docNo = binding.etDocNo.text.toString()
        val dob = binding.etDob.text.toString()
        val doe = binding.etDoe.text.toString()

        if (docNo.isEmpty() || dob.isEmpty() || doe.isEmpty()) {
            toast(getString(R.string.mrz_fill_hint))
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                binding.tvNfcTitle.text = getString(R.string.nfc_reading)
                binding.pbNfc.progress = 20
                startNfcProgressAnimation()
            }

            try {
                val nonceBytes = viewModel.handshakeNonce?.toByteArray(Charsets.UTF_8) ?: ByteArray(8)
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val hash = digest.digest(nonceBytes)
                val challenge = hash.copyOf(8)

                val passportData = PassportReader.readPassport(tag, docNo, dob, doe, challenge)
                nfcRetryCount = 0
                viewModel.pendingPassportData = passportData

                // Hızlı-başarısızlık: desteklenmeyen belgeyi (ör. JPEG2000 DG2 ya da AA-desteksiz pasaport)
                // BURADA durdur. Aksi halde kullanıcı tüm liveness'i boşa yapıp en sonda enclave'in
                // ERR_ACTIVE_AUTH'una çarpıyor; üstelik fotoğraf çözülemediğinde yüz eşleştirme sessizce
                // atlanıyordu (güvenlik boşluğu). PII yok — yalnız verdict + ihraç eden ülke loglanır.
                val issuer = passportData.dg1.mrzInfo?.issuingState ?: ""
                val docCode = passportData.dg1.mrzInfo?.documentCode ?: ""

                // Yaş kapısı DocumentSupport'tan ÖNCE: 15 yaşını doldurmamış birinin kartı zaten
                // fotoğrafsız düzenlenir. Önce fotoğrafa bakılırsa kullanıcı "çipte fotoğraf yok"
                // mesajını alır ve fotoğraflı kart çıkartınca çözüleceğini sanar — çözülmez, engel
                // yaştır. PII yok: yalnız verdict loglanır, doğum tarihi ASLA loglanmaz.
                val ageVerdict = AgePolicy.evaluate(passportData.dg1.mrzInfo?.dateOfBirth)
                if (ageVerdict == AgePolicy.Verdict.UNDER_MINIMUM_AGE) {
                    AppLog.warning("Kayıt reddedildi: asgari yaş sınırı karşılanmıyor", "NFC")
                    hadErrorInFlow = true
                    viewModel.pendingPassportData = null
                    com.verifyblind.mobile.util.FlowTelemetry.nfcFailed(
                        "age_below_minimum", viewModel.handshakeNonce)
                    withContext(Dispatchers.Main) {
                        stopNfcProgressAnimation()
                        stopNfcPulseAnimation()
                        binding.tvNfcTitle.text = getString(R.string.doc_age_below_minimum_title)
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(getString(R.string.doc_age_below_minimum_title))
                            .setMessage(getString(R.string.doc_age_below_minimum))
                            .setPositiveButton(android.R.string.ok) { _, _ -> offerFeedbackThenFinish() }
                            .setOnCancelListener { offerFeedbackThenFinish() }
                            .show()
                    }
                    return@launch
                }

                val support = DocumentSupport.evaluate(
                    issuer, docCode,
                    passportData.faceImage, passportData.dg15Bytes, passportData.activeAuthSignature,
                    chipSignatureReadable = com.verifyblind.mobile.nfc.ChipSignatureCheck.isReadable(
                        passportData.dg15Bytes, passportData.activeAuthSignature))

                // Bozuk çip okuması bir BELGE sorunu değil: kullanıcıya "desteklenmiyor" demek yanlış
                // olur, kartı yeniden okutması yeter. Akış NFC adımında kalır — aksi halde ~90 saniyelik
                // canlılık testini boşuna yapıp en sonda sunucudan reddediliyordu. Üst üste birkaç
                // denemede düzelmezse KARARI SUNUCUYA BIRAKIRIZ: istemci kontrolü yapısal bir ipucudur,
                // kullanıcıyı kilitlememeli.
                if (support == DocumentSupport.Verdict.CHIP_SIGNATURE_UNREADABLE &&
                    chipRetryCount < MAX_CHIP_SIGNATURE_RETRIES
                ) {
                    chipRetryCount++
                    AppLog.warning("Çip imzası bozuk okundu (deneme $chipRetryCount) — yeniden okutma isteniyor", "NFC")
                    viewModel.pendingPassportData = null
                    withContext(Dispatchers.Main) {
                        stopNfcProgressAnimation()
                        stopNfcPulseAnimation()
                        binding.tvNfcTitle.text = getString(R.string.doc_chip_unreadable_title)
                        // İlk uyarı kısa; ısrar ederse fiziksel sebepleri söyle (kılıf, arkadaki
                        // kartlar, hareket). Bozuk AA okumasının pratikteki sebepleri bunlar.
                        val advice = if (chipRetryCount == 1) R.string.doc_chip_unreadable
                                     else R.string.doc_chip_unreadable_retry
                        Toast.makeText(this@MainActivity, getString(advice), Toast.LENGTH_LONG).show()
                        showNfcScanningScreen()
                    }
                    return@launch
                }

                if (support != DocumentSupport.Verdict.SUPPORTED &&
                    support != DocumentSupport.Verdict.CHIP_SIGNATURE_UNREADABLE
                ) {
                    AppLog.warning("Desteklenmeyen belge: $support ihraçÜlke=$issuer belgeKodu=$docCode", "NFC")
                    val msg = when (support) {
                        DocumentSupport.Verdict.UNSUPPORTED_COUNTRY  -> getString(R.string.doc_unsupported_country)
                        DocumentSupport.Verdict.UNSUPPORTED_DOC_TYPE -> getString(R.string.doc_unsupported_doc_type)
                        DocumentSupport.Verdict.NO_FACE_IMAGE        -> getString(R.string.doc_no_face)
                        DocumentSupport.Verdict.UNSUPPORTED_IMAGE    -> getString(R.string.doc_unsupported_image)
                        DocumentSupport.Verdict.NO_ACTIVE_AUTH       -> getString(R.string.doc_unsupported_no_aa)
                        else                                         -> getString(R.string.doc_unsupported_generic)
                    }
                    // Fotoğrafsız kart bir "desteklenmeyen belge" değil, geçerli bir TC kimlik
                    // kartıdır — başlık da mesaj da bunu yansıtmalı, aksi halde kullanıcı elindeki
                    // kartın sahte/yanlış olduğunu sanır.
                    val title = if (support == DocumentSupport.Verdict.NO_FACE_IMAGE)
                        getString(R.string.doc_no_face_title) else getString(R.string.doc_unsupported_title)
                    hadErrorInFlow = true
                    // Alt sebep ayrı etiketlenir: fotoğrafsız kart oranını ölçebilmek için
                    // (15-20 yaş bandındaki fotoğrafsız kart kuyruğu — 15 altı kartlar 5 yıl geçerli).
                    val failReason = if (support == DocumentSupport.Verdict.NO_FACE_IMAGE)
                        "doc_no_face" else "doc_unsupported"
                    com.verifyblind.mobile.util.FlowTelemetry.nfcFailed(failReason, viewModel.handshakeNonce)
                    viewModel.pendingPassportData = null // güvenlik: desteklenmeyen veriyle akışa devam etme
                    withContext(Dispatchers.Main) {
                        stopNfcProgressAnimation()
                        stopNfcPulseAnimation()
                        binding.tvNfcTitle.text = title
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(title)
                            .setMessage(msg)
                            .setPositiveButton(android.R.string.ok) { d, _ ->
                                d.dismiss()
                                offerFeedbackThenFinish()
                            }
                            .setCancelable(true)
                            .setOnCancelListener { offerFeedbackThenFinish() }
                            .show()
                    }
                    return@launch
                }
                com.verifyblind.mobile.util.FlowTelemetry.reached(com.verifyblind.mobile.util.FlowTelemetry.STEP_NFC, viewModel.handshakeNonce)

                withContext(Dispatchers.Main) {
                    stopNfcProgressAnimation()
                    binding.tvNfcTitle.text = getString(R.string.nfc_completed)
                    binding.pbNfc.progress = 100
                    stopNfcPulseAnimation()
                    // Change inner circle to green on success
                    binding.nfcCircleInner.background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_success_circle)
                    submitCardOnly()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    stopNfcProgressAnimation()
                    retryNfcOrShowError(e)
                }
            }
        }
    }


    /** Kart okundu: yüz adımı yok, kart doğrudan enclave'e gider (yüz yalnız QR'da). */
    private fun submitCardOnly() {
        val passportData = viewModel.pendingPassportData
        if (passportData == null) {
            toast(getString(R.string.err_passport_data_lost))
            return
        }
        updateStepperState(5)
        showProcessingScreen(getString(R.string.creating_identity))
        lifecycleScope.launch(Dispatchers.IO) {
            viewModel.finalizeRegistration(this@MainActivity, passportData) { status ->
                withContext(Dispatchers.Main) { binding.tvProcessingTitle.text = status }
            }
        }
    }

    // ──────────────────────── Deep Link ────────────────────────

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri = intent.data
            if (uri != null && uri.scheme == "https" && uri.host == "app.verifyblind.com" && uri.path?.startsWith("/request") == true) {
                viewModel.isDeepLinkFlow = true
                val nonce = uri.getQueryParameter("nonce")
                val pkHash = uri.getQueryParameter("pk_hash")

                if (!nonce.isNullOrEmpty()) {
                    // Item 3a: deeplink aktif ekranı (kamera/demo) preempt eder — durdur/resetle, login her zaman başlasın.
                    demoMrzJob?.cancel(); demoConsentJob?.cancel()
                    cameraManager.stopCamera(resetToHome = false)
                    // Önceki farklı bir login sürüyorsa nonce'unu iptal et (partner'ı bekletmede bırakma).
                    val prev = viewModel.activeLoginNonce
                    if (!prev.isNullOrEmpty() && prev != nonce) {
                        lifecycleScope.launch(Dispatchers.IO) { viewModel.cancelQrNonce(prev) }
                    }
                    viewModel.returnUrl = uri.getQueryParameter("return")
                    viewModel.activeLoginNonce = nonce
                    viewModel.partnerAppReturnScheme = null // fetchPartnerInfo dolduracak (kayıtlı şema)
                    showProcessingScreen(getString(R.string.please_wait), qrMode = true)
                    viewModel.fetchPartnerInfo(this, nonce, pkHash, fromDeepLink = true)
                } else {
                    toast(getString(R.string.invalid_request))
                    finishDeepLinkFlowOrUpdateUi()
                }
            }
        }
    }

    /**
     * Kayıt hatasından sonra "bir sorun mu yaşadınız?" teklifi — uygunsa. Yalnız HATA sonrası ve
     * sıklık sınırlı (bkz. FlowFeedbackPrompt). Uygun değilse akış normal şekilde kapanır.
     */
    private fun offerFeedbackThenFinish(onDone: () -> Unit = { finishDeepLinkFlowOrUpdateUi() }) {
        // Kart ekleme akışının TÜM yarıda-kalma çıkışları buradan geçer (desteklenmeyen belge, rıza
        // reddi, sunucu reddi, canlılık iptali, kamera/NFC kapatma, stepper geri) → kilidi bastıran
        // bayraklar da burada düşer (bkz. clearFlowLockSuppression).
        clearFlowLockSuppression()
        viewModel.dropPendingRequest()
        // Akış burada biter (başarısızlık ya da yarıda bırakma) — Sentry akış etiketi düşer ki
        // bundan sonraki olaylar bitmiş bir akışa bağlanmasın. Başarı yolu FlowTelemetry.reached
        // içinde kendi kendine temizlenir.
        com.verifyblind.mobile.util.FlowTelemetry.endFlow()
        // Hata sonrası VE yarıda bırakma sonrası sorulur. Neden ikincisi de: bir hatayı sunucu
        // zaten açıklıyor (kod, profil, skor) — yarıda bırakanlar hakkındaysa huninin "hangi
        // adımda kaybettik" demesi dışında hiçbir şey bilmiyoruz, tek kaynak kullanıcı.
        // Hazırlık ekranından geri dönene sorulmaz: henüz hiçbir şey denemedi.
        val step = furthestFlowStep
        // Akışın yüz/çip görüntüleri, geri bildirim kutusu açılmayacaksa hemen silinir.
        val deleteFlowImages = { com.verifyblind.mobile.util.FlowImageFiles.deleteAll(this) }
        // Demo akışı gerçek bir deneme değil — geri bildirim istatistiğini de kirletmemeli.
        if (viewModel.isDemoMode || step == null ||
            !com.verifyblind.mobile.util.FlowFeedbackPrompt.shouldOffer(this)
        ) {
            deleteFlowImages()
            onDone()
            return
        }
        // "Hayır" dense de sayaç işler — amaç sıklığı sınırlamak, cevabı kaydetmek değil.
        com.verifyblind.mobile.util.FlowFeedbackPrompt.markShown(this)
        val subject = com.verifyblind.mobile.util.FlowFeedbackPrompt.subject(this, step)
        // Yarıda bırakana "bir sorun mu yaşadınız?" demek başarısızlık varsayar; oysa telefonu
        // çalmış da olabilir. Metin suçlayıcı değil, davetkâr olmalı.
        val titleRes = if (hadErrorInFlow) R.string.feedback_prompt_title else R.string.feedback_prompt_title_left
        val msgRes = if (hadErrorInFlow) R.string.feedback_prompt_message else R.string.feedback_prompt_message_left
        AlertDialog.Builder(this)
            .setTitle(getString(titleRes))
            .setMessage(getString(msgRes))
            .setPositiveButton(getString(R.string.feedback_prompt_yes)) { _, _ ->
                onDone()
                if (!::navController.isInitialized) {
                    deleteFlowImages()
                } else {
                    // Yalnız kutunun teklif edeceği iki kare kalır; onları da kutu kapanınca
                    // FeedbackFragment siler.
                    com.verifyblind.mobile.util.FlowImageFiles.deleteAll(
                        this@MainActivity, keep = listOf(viewModel.userSelfiePath, viewModel.chipAlignedPath))
                    navController.navigate(
                        R.id.nav_feedback,
                        android.os.Bundle().apply {
                            putString("subject", subject)
                            // Fotoğraf YOLU taşınır; okunması kullanıcının onayına bağlı.
                            putString("photo_path", viewModel.userSelfiePath)
                            // Çip kırpımı AYRI bir kutuya bağlı — selfie onayı bunu açmaz.
                            putString("chip_photo_path", viewModel.chipAlignedPath)
                            // Skaler ölçüler: mesajın sonuna eklenir, rıza gerektirmez (görüntü değil).
                            putString("liveness_diag", viewModel.livenessDiagnostics)
                            putString("flow_id", com.verifyblind.mobile.util.FlowTelemetry.currentFlowId)
                        })
                }
            }
            .setNegativeButton(getString(R.string.feedback_prompt_no)) { _, _ -> deleteFlowImages(); onDone() }
            .setOnCancelListener { deleteFlowImages(); onDone() }
            .show()
    }

    // ──────────────────────── UI State ────────────────────────

    fun updateUiState() {
        viewModel.loadTicket()
        currentAddCardStep = 0
        stopNfcPulseAnimation()

        if (isAuthenticated) {
            binding.layoutAppLock.visibility = android.view.View.GONE
        }

        binding.mainNavHost.visibility = android.view.View.VISIBLE
        binding.viewFlipper.visibility = android.view.View.GONE
        binding.tvStatus.visibility = android.view.View.GONE
        binding.layoutStepperHeader.visibility = android.view.View.GONE
        binding.layoutStepperRow.visibility = android.view.View.GONE
        syncStatusBarIcons()

        supportFragmentManager.setFragmentResult("wallet_update", Bundle())
    }

    private fun updateVisibility(destinationId: Int) {
        if (binding.layoutAppLock.visibility == android.view.View.VISIBLE) return
        binding.tvStatus.visibility = android.view.View.GONE
        binding.viewFlipper.visibility = android.view.View.GONE
        binding.mainNavHost.visibility = android.view.View.VISIBLE
        syncStatusBarIcons()
    }

    // ──────────────────────── Scan Flows ────────────────────────

    fun startScanFlow() {
        when {
            viewModel.isHandshakeFailed -> showHandshakeErrorWarning { startLoginFlow() }
            viewModel.isLoginHandshakeSuccessful -> startLoginFlow()
            else -> {
                // Handshake henüz tamamlanmadı — ekran ortasında bekletici göster, tamamlanınca devam et
                showProcessingScreen(getString(R.string.please_wait), qrMode = true)
                lifecycleScope.launch {
                    viewModel.ensureLoginHandshake(this@MainActivity)
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (viewModel.isLoginHandshakeSuccessful) {
                            startLoginFlow()
                        } else {
                            updateUiState()
                            showHandshakeErrorWarning { startLoginFlow() }
                        }
                    }
                }
            }
        }
    }

    fun startAddCardFlow(demo: Boolean = false) {
        // Yarıda bırakılan demo akışının bayrağı gerçek kart eklemeye taşınmasın.
        viewModel.isDemoMode = demo
        if (!viewModel.isDemoMode) {
            val nfc = NfcAdapter.getDefaultAdapter(this)
            if (nfc == null) {
                viewModel.dropPendingRequest()
                showMessage(getString(R.string.nfc_not_found_title), getString(R.string.nfc_not_found_message)) { updateUiState() }
                return
            }
            if (!nfc.isEnabled) {
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.nfc_disabled_title))
                    .setMessage(getString(R.string.nfc_disabled_message))
                    .setPositiveButton(getString(R.string.btn_go_to_settings)) { _, _ ->
                        startActivity(Intent(android.provider.Settings.ACTION_NFC_SETTINGS))
                        updateUiState()
                    }
                    .setNegativeButton(getString(R.string.btn_cancel)) { _, _ ->
                        viewModel.dropPendingRequest()
                        updateUiState()
                    }
                    .setCancelable(false)
                    .show()
                return
            }
        }

        // Show Hazırlık (Prepare) screen — Step 1
        binding.viewFlipper.displayedChild = 5
        binding.viewFlipper.visibility = android.view.View.VISIBLE
        binding.mainNavHost.visibility = android.view.View.GONE
        updateStepperState(1)
        com.verifyblind.mobile.util.FlowTelemetry.startFlow(viewModel.isDemoMode)   // yeni kart ekleme denemesi -> yeni huni gruplama anahtari
        hadErrorInFlow = false
        furthestFlowStep = null
        chipRetryCount = 0

        // Onay kutuları yalnız gerçek kartta. Normal akışta DAİMA elle işaretlenir, ön-seçili gelmez.
        // Demoda kutu yok, akış 3 sn sonra kendiliğinden başlar.
        demoConsentJob?.cancel()
        binding.cbTermsCardAdd.isChecked = false
        binding.cbKvkkConsentCardAdd.isChecked = false
        binding.cbBiometricCardAdd.isChecked = false
        binding.layoutKvkkCardAdd.visibility =
            if (viewModel.isDemoMode) android.view.View.GONE else android.view.View.VISIBLE
        updateCardAddStartButton()
        if (viewModel.isDemoMode) {
            demoConsentJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(3000)
                if (viewModel.isDemoMode && currentAddCardStep == 1) {
                    binding.btnStartCardAdd.performClick()
                }
            }
        }

        // Demo mode'da handshake gerekmez; normal flow'da arka planda hazırla
        if (!viewModel.isDemoMode) {
            lifecycleScope.launch {
                viewModel.ensureHandshake(this@MainActivity)
                trackFlowHandshake()
            }
        }
    }

    /**
     * Huni "Başlatıldı" adımı — kart ekleme akışı AÇILDI ve sunucuyla el sıkışıldı.
     *
     * Olay bilerek akışın içinden gönderilir, `performHandshake()` içinden DEĞİL: handshake
     * uygulama açılışında arka planda da yapılır ve o an ortada bir akış yoktur. Eski hâlinde satır
     * `startFlow()` öncesindeki flow_id'ye düşüyor, gerçek akış ise handshake taze olduğu için
     * `ensureHandshake()`in erken dönüşü yüzünden hiç "Başlatıldı" üretmiyordu — hunide her
     * uygulama açılışı sahte bir başlangıç, her gerçek akış MRZ'den başlayan bir kayıt oluyordu.
     *
     * Birden çok yerden çağrılması güvenlidir: FlowTelemetry aynı adımı akış başına tek kez yollar.
     */
    private fun trackFlowHandshake() {
        if (!viewModel.isHandshakeSuccessful) return
        com.verifyblind.mobile.util.FlowTelemetry.reached(
            com.verifyblind.mobile.util.FlowTelemetry.STEP_HANDSHAKE, viewModel.handshakeNonce)
    }

    fun startDemoAddCardFlow() {
        // Demo kart her sitede çalışır ama gerçek birini kanıtlamaz: sonuç işaretli gider, gerçek
        // sitede yaş cevabı dönmez. Bu kişiye baştan söylenir.
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.demo_card_notice_title))
            .setMessage(getString(R.string.demo_card_notice_message))
            .setPositiveButton(getString(R.string.common_ok)) { _, _ ->
                startAddCardFlow(demo = true)
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun startLoginFlow() {
        // Elle QR tarama — deeplink/app-return durumunu temizle (bayat return URL sızmasın).
        viewModel.isDeepLinkFlow = false
        viewModel.returnUrl = null
        viewModel.partnerAppReturnScheme = null
        viewModel.activeLoginNonce = null

        binding.viewFlipper.displayedChild = 2
        binding.viewFlipper.visibility = android.view.View.VISIBLE
        binding.mainNavHost.visibility = android.view.View.GONE
        syncStatusBarIcons()

        cameraManager.setCameraOverlay(isQr = true)
        checkCameraPermissionAndStart(isQr = true)

        // QR tarama başlarken login-handshake'i arka planda hazırla (sadece attestation)
        lifecycleScope.launch { viewModel.ensureLoginHandshake(this@MainActivity) }
    }

    // ──────────────────────── Girişte canlı yüz ────────────────────────

    /** [captureLoginFace] için sonucu bekleyen askıya alınmış çağrı. */
    private var loginFaceContinuation:
        kotlin.coroutines.Continuation<com.verifyblind.mobile.api.LoginFaceProof?>? = null

    /** Son iptalin sebebi ([LoginFaceActivity.FAIL_REASON_MOVE] → "hareketi göremedik" mesajı). */
    private var lastLoginFaceFailReason: String? = null
    private val LOGIN_FACE_NO_CAMERA_PERMISSION = "no_camera_permission"

    /** Kamera izni isteminin cevabını bekleyen askıya alınmış çağrı. */
    private var cameraPermissionContinuation: kotlin.coroutines.Continuation<Boolean>? = null

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val cont = cameraPermissionContinuation
        cameraPermissionContinuation = null
        cont?.resumeWith(Result.success(granted))
    }

    private val loginFaceLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cont = loginFaceContinuation
        loginFaceContinuation = null
        if (cont == null) return@registerForActivityResult

        val selfiePath = result.data?.getStringExtra(LoginFaceActivity.EXTRA_USER_SELFIE)
        val cropPath = result.data?.getStringExtra(LoginFaceActivity.EXTRA_ANTISPOOF_CROP)
        val moveProofPath = result.data?.getStringExtra(LoginFaceActivity.EXTRA_MOVE_PROOF)
        lastLoginFaceFailReason = result.data?.getStringExtra(LoginFaceActivity.EXTRA_FAIL_REASON)
        if (result.resultCode != RESULT_OK || selfiePath == null || cropPath == null) {
            // Başarısız ya da yarıda kalan denemenin kareleri de diskte kalmaz; yolları dönmemiş
            // olsa bile adlarıyla silinir.
            com.verifyblind.mobile.util.FlowImageFiles.deleteAll(this@MainActivity)
            cont.resumeWith(Result.success(null))
            return@registerForActivityResult
        }

        val proof = runCatching {
            val metrics = result.data?.getStringExtra(LoginFaceActivity.EXTRA_FRAME_METRICS)?.let { json ->
                runCatching {
                    com.google.gson.Gson().fromJson(
                        json, com.verifyblind.mobile.api.DeviceFrameMetrics::class.java)
                }.getOrNull()
            }
            // Tek hareketin kanıtı — okunamazsa istisna → proof null → giriş GÖNDERİLMEZ
            // (hareket istendiyse onsuz gitmek, eski istemci gibi kapıyı atlamak olurdu).
            val moveProof = moveProofPath?.let { path ->
                com.google.gson.Gson().fromJson(
                    java.io.File(path).readText(), com.verifyblind.mobile.api.ChoreographyProof::class.java)
                    ?: throw IllegalStateException("hareket kanıtı boş")
            }
            com.verifyblind.mobile.api.LoginFaceProof(
                userSelfie = android.util.Base64.encodeToString(
                    java.io.File(selfiePath).readBytes(), android.util.Base64.NO_WRAP),
                antiSpoofCrop = android.util.Base64.encodeToString(
                    java.io.File(cropPath).readBytes(), android.util.Base64.NO_WRAP),
                deviceMetrics = metrics,
                choreographyProof = moveProof,
            )
        }.getOrElse {
            com.verifyblind.mobile.util.AppLog.error("Giriş karesi okunamadı", "Login", it)
            null
        }
        // Kareler diskte kalmasın: bu dosyalar kullanıcının canlı yüzü ve gönderim dışında
        // hiçbir işe yaramıyorlar.
        runCatching { java.io.File(selfiePath).delete() }
        runCatching { java.io.File(cropPath).delete() }
        moveProofPath?.let { runCatching { java.io.File(it).delete() } }
        cont.resumeWith(Result.success(proof))
    }

    /**
     * Girişte canlı yüz karesini toplar. null = kare alınamadı / kullanıcı vazgeçti → çağıran
     * giriş isteğini GÖNDERMEZ (fail-closed).
     *
     * @param nonce QR isteğinin nonce'u — doğrulamanın tek hareketi ondan türetilir
     *   ([com.verifyblind.mobile.util.LoginEvent]); enclave aynı nonce'tan aynısını türetip ölçer.
     */
    private suspend fun captureLoginFace(
        faceRefB64: String? = null,
        nonce: String? = null,
    ): com.verifyblind.mobile.api.LoginFaceProof? {
        lastLoginFaceFailReason = null
        // İzin istemi ve yüz ekranı bu activity'yi durdurur; uygulama kilidi akışın ortasında
        // açılmasın. Bayrağı handleBiometricDecrypt'in finally'si bırakır.
        viewModel.isCryptoOperationActive = true
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            // QR taraması izni zaten almış oluyor; buraya yalnız deeplink/bildirim gibi kamerayı
            // hiç açmamış yollar düşer.
            val granted = kotlin.coroutines.suspendCoroutine<Boolean> { cont ->
                cameraPermissionContinuation = cont
                cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
            }
            if (!granted) {
                lastLoginFaceFailReason = LOGIN_FACE_NO_CAMERA_PERMISSION
                return null
            }
        }
        return kotlin.coroutines.suspendCoroutine { cont ->
            loginFaceContinuation = cont
            loginFaceLauncher.launch(
                android.content.Intent(this, LoginFaceActivity::class.java).apply {
                    // Ekrandaki % göstergesi için; referans cihazdan DIŞARI çıkmaz.
                    putExtra(LoginFaceActivity.EXTRA_FACE_REF_B64, faceRefB64)
                    if (!nonce.isNullOrEmpty()) {
                        putExtra(LoginFaceActivity.EXTRA_LOGIN_EVENTS,
                            com.verifyblind.mobile.util.LoginEvent.forNonceV3(nonce).map { it.code }.toIntArray())
                    }
                })
        }
    }

    // ──────────────────────── Camera Permission ────────────────────────

    private fun checkCameraPermissionAndStart(isQr: Boolean) {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA)
            == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            startCameraWithCallbacks(isQr)
        } else {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), if (isQr) 1002 else 1001)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Sadece kamera izni request'lerini handle et. ActivityResultLauncher API'sı da bu
        // callback'i tetikliyor; filtre olmayınca POST_NOTIFICATIONS gibi alakasız izinler
        // verildiğinde de buraya düşüp kamerayı yanlış modda başlatıyorduk.
        if (requestCode != 1001 && requestCode != 1002) return
        if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startCameraWithCallbacks(requestCode == 1002)
        } else {
            // Tek bir toast yetmiyordu: kullanıcı hiçbir zaman görüntü gelmeyecek olan BOŞ kamera
            // ekranında kalıyor ve neyin eksik olduğunu ya da nereden düzelteceğini öğrenemiyordu.
            // iOS aynı durumda ekran-İÇİ açıklama gösteriyor (parite denetimi 2026-09-03, D-11).
            showMessage(
                getString(R.string.liveness_camera_permission_title),
                getString(R.string.liveness_camera_permission_body),
                actionLabel = getString(R.string.btn_go_to_settings),
                onAction = { openAppSettings(); offerFeedbackThenFinish { updateUiState() } },
                onDismiss = { offerFeedbackThenFinish { updateUiState() } }
            )
        }
    }

    /**
     * Uygulamanın sistem ayarları sayfası — reddedilmiş bir izni kullanıcı ancak oradan geri verebilir.
     * Açılamazsa sessiz kalınır: diyalogdaki metin ne yapılacağını zaten anlatıyor.
     */
    private fun openAppSettings() {
        try {
            startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.fromParts("package", packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            AppLog.info("Uygulama ayarları açılamadı: ${e.javaClass.simpleName}", "VerifyBlind")
        }
    }

    private fun startCameraWithCallbacks(isQr: Boolean) {
        if (!isQr && currentAddCardStep in 1..2) {
            updateStepperState(2)
        }
        cameraManager.startCamera(
            isQr = isQr,
            onQrDetected = { qrData -> handleQrDetected(qrData) },
            onMrzDetected = { docNo, dob, expiry, documentType -> handleMrzDetected(docNo, dob, expiry, documentType) }
        )
        // Demo: kamera 2 saniye açık kalır, ardından sahte MRZ enjekte edilir
        if (!isQr && viewModel.isDemoMode) {
            demoMrzJob?.cancel()
            demoMrzJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(2000)
                withContext(Dispatchers.Main) {
                    if (viewModel.isDemoMode) {
                        cameraManager.stopCamera(resetToHome = false)
                        handleMrzDetected("A12345678", "920101", "301231", "ID")
                    }
                }
            }
        }
    }

    private fun handleQrDetected(qrData: String) {
        var nonce: String? = null
        var pkHash: String? = null

        // Öncelik 1: Deeplink URL formatı (https://app.verifyblind.com/request?nonce=...&pk_hash=...)
        try {
            val uri = android.net.Uri.parse(qrData)
            if (uri.scheme == "https" && uri.host == "app.verifyblind.com") {
                nonce = uri.getQueryParameter("nonce")
                pkHash = uri.getQueryParameter("pk_hash")
            }
        } catch (_: Exception) { }

        // Öncelik 2: JSON fallback (geriye uyumluluk — {"nonce":"...","pk_hash":"..."})
        if (nonce == null) {
            try {
                val json = com.google.gson.JsonParser().parse(qrData).asJsonObject
                if (json.has("nonce")) nonce = json.get("nonce").asString
                if (json.has("pk_hash")) pkHash = json.get("pk_hash").asString
            } catch (_: Exception) { }
        }

        if (nonce != null) {
            cameraManager.stopCamera()
            // Taranan QR akışı (deeplink değil) — app-return yok; nonce'u takip et ki yarıda kalırsa iptal edilsin.
            viewModel.returnUrl = null
            viewModel.activeLoginNonce = nonce
            showProcessingScreen(getString(R.string.please_wait), qrMode = true)
            viewModel.fetchPartnerInfo(this, nonce, pkHash)
        } else {
            toast(getString(R.string.invalid_qr))
            updateUiState()
        }
    }

    private fun handleMrzDetected(docNo: String, dob: String, expiry: String, documentType: String) {
        binding.etDocNo.setText(PassportReader.cleanDocNo(docNo))
        binding.etDob.setText(PassportReader.correctDateInput(dob))
        binding.etDoe.setText(PassportReader.correctDateInput(expiry))
        viewModel.detectedDocumentType = documentType
        cameraManager.stopCamera(resetToHome = false)
        lifecycleScope.launch {
            showNfcScanningScreen()
            if (viewModel.isDemoMode) {
                // Demo: handshake gerekmez, NFC ekranı ~2s sonra otomatik geçer
                demoProceedAfterNfc()
                return@launch
            }
            if (!viewModel.isHandshakeSuccessful) {
                binding.tvNfcTitle.text = getString(R.string.nfc_connecting_server)
                viewModel.ensureHandshake(this@MainActivity)
                if (!viewModel.isHandshakeSuccessful) {
                    // Eskiden: tek bir toast + sessizce cüzdana dönüş. Uçak modundaki kullanıcı MRZ'yi
                    // okutup bir toast görüp atılıyordu — hata ekranı yok, açıklama yok, "Yeniden Dene"
                    // yok, geri bildirim sorulmuyor ve Sentry akış etiketi asılı kalıyordu.
                    // iOS aynı durumu `.failed` ekranıyla kapatıp geri bildirim teklif ediyor
                    // (parite denetimi 2026-09-03, O-7).
                    hadErrorInFlow = true
                    showHandshakeErrorWarning(
                        onSuccess = {
                            binding.tvNfcTitle.text = getString(R.string.nfc_card_searching)
                            trackFlowHandshake()
                        },
                        onCancel = { offerFeedbackThenFinish { updateUiState() } }
                    )
                    return@launch
                }
                binding.tvNfcTitle.text = getString(R.string.nfc_card_searching)
            }
            // Akış başındaki handshake düşmüş olabilir (bağlantı yok / TTL doldu) — huni
            // "Başlatıldı" satırı burada telafi edilir, yoksa akış MRZ'den başlamış görünür.
            trackFlowHandshake()
        }
    }

    private fun demoProceedAfterNfc() {
        lifecycleScope.launch {
            kotlinx.coroutines.delay(2000)
            if (!viewModel.isDemoMode || !isNfcScanScreenActive) return@launch
            withContext(Dispatchers.Main) {
                stopNfcProgressAnimation()
                binding.tvNfcTitle.text = getString(R.string.nfc_completed)
                binding.pbNfc.progress = 100
                stopNfcPulseAnimation()
                binding.nfcCircleInner.background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_success_circle)
                updateStepperState(5)
                showProcessingScreen(getString(R.string.creating_identity))
                lifecycleScope.launch(Dispatchers.IO) {
                    viewModel.completeDemoRegistration(this@MainActivity)
                }
            }
        }
    }

    // ──────────────────────── UI Screens ────────────────────────

    /**
     * Updates the stepper header to reflect the current step.
     * step=1: Hazırlık active, 2: MRZ active, 3: NFC active, 4: Yüz active, 5: all done
     */
    private fun updateStepperState(step: Int) {
        currentAddCardStep = step
        val reached = when (step) {
            2 -> com.verifyblind.mobile.util.FlowFeedbackPrompt.FlowStep.MRZ
            3 -> com.verifyblind.mobile.util.FlowFeedbackPrompt.FlowStep.NFC
            4 -> com.verifyblind.mobile.util.FlowFeedbackPrompt.FlowStep.LIVENESS
            5 -> com.verifyblind.mobile.util.FlowFeedbackPrompt.FlowStep.SUBMIT
            else -> null
        }
        if (reached != null && (furthestFlowStep == null || reached.ordinal > furthestFlowStep!!.ordinal)) {
            furthestFlowStep = reached
        }

        // Show the stepper header during card-add flow
        // Hide for QR scan flow (step == 0)
        val showStepper = step in 1..5
        binding.layoutStepperHeader.visibility = if (showStepper) android.view.View.VISIBLE else android.view.View.GONE
        binding.layoutStepperRow.visibility = if (showStepper) android.view.View.VISIBLE else android.view.View.GONE
        syncStatusBarIcons()

        if (!showStepper) return

        val blue = R.drawable.bg_stepper_dot_active
        val gray = R.drawable.bg_stepper_dot_inactive
        val blueColor = ContextCompat.getColor(this, R.color.sv_secondary)
        val grayColor = ContextCompat.getColor(this, R.color.sv_on_surface_variant)
        val blueLineDrawable = ContextCompat.getDrawable(this, R.drawable.bg_stepper_line_active)
        val grayLineDrawable = ContextCompat.getDrawable(this, R.drawable.bg_stepper_line_inactive)

        fun applyStep(
            dot: android.view.View, num: android.widget.TextView,
            check: android.widget.ImageView, label: android.widget.TextView,
            line: android.view.View?, stepN: Int
        ) {
            when {
                stepN < step -> { // Done
                    dot.background = ContextCompat.getDrawable(this, blue)
                    num.visibility = android.view.View.GONE
                    check.visibility = android.view.View.VISIBLE
                    label.setTextColor(blueColor)
                    line?.background = blueLineDrawable
                }
                stepN == step -> { // Active
                    dot.background = ContextCompat.getDrawable(this, blue)
                    num.visibility = android.view.View.VISIBLE
                    check.visibility = android.view.View.GONE
                    label.setTextColor(blueColor)
                    label.setTypeface(null, android.graphics.Typeface.BOLD)
                    line?.background = grayLineDrawable
                }
                else -> { // Pending
                    dot.background = ContextCompat.getDrawable(this, gray)
                    num.visibility = android.view.View.VISIBLE
                    check.visibility = android.view.View.GONE
                    label.setTextColor(grayColor)
                    label.setTypeface(null, android.graphics.Typeface.NORMAL)
                    line?.background = grayLineDrawable
                }
            }
        }

        applyStep(binding.stepDot1, binding.stepNum1, binding.stepCheck1, binding.stepLabel1, binding.stepLine1, 1)
        applyStep(binding.stepDot2, binding.stepNum2, binding.stepCheck2, binding.stepLabel2, binding.stepLine2, 2)
        applyStep(binding.stepDot3, binding.stepNum3, binding.stepCheck3, binding.stepLabel3, null, 3)
    }

    private fun startNfcPulseAnimation() {
        stopNfcPulseAnimation()
        val outer = binding.nfcCircleOuter
        val mid = binding.nfcCircleMid

        val outerScaleX = android.animation.ObjectAnimator.ofFloat(outer, android.view.View.SCALE_X, 0.85f, 1.15f, 0.85f).apply {
            duration = 2000; repeatCount = android.animation.ObjectAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        val outerScaleY = android.animation.ObjectAnimator.ofFloat(outer, android.view.View.SCALE_Y, 0.85f, 1.15f, 0.85f).apply {
            duration = 2000; repeatCount = android.animation.ObjectAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        val outerAlpha = android.animation.ObjectAnimator.ofFloat(outer, android.view.View.ALPHA, 0.4f, 0.9f, 0.4f).apply {
            duration = 2000; repeatCount = android.animation.ObjectAnimator.INFINITE
        }
        val midScaleX = android.animation.ObjectAnimator.ofFloat(mid, android.view.View.SCALE_X, 0.9f, 1.1f, 0.9f).apply {
            duration = 2500; repeatCount = android.animation.ObjectAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        val midScaleY = android.animation.ObjectAnimator.ofFloat(mid, android.view.View.SCALE_Y, 0.9f, 1.1f, 0.9f).apply {
            duration = 2500; repeatCount = android.animation.ObjectAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }

        nfcPulseAnimSet = android.animation.AnimatorSet().apply {
            playTogether(outerScaleX, outerScaleY, outerAlpha, midScaleX, midScaleY)
            start()
        }
    }

    private fun stopNfcPulseAnimation() {
        nfcPulseAnimSet?.cancel()
        nfcPulseAnimSet = null
        // Reset scale/alpha
        try {
            binding.nfcCircleOuter.apply { scaleX = 1f; scaleY = 1f; alpha = 1f }
            binding.nfcCircleMid.apply { scaleX = 1f; scaleY = 1f }
        } catch (e: Exception) { }
    }

    private fun startNfcProgressAnimation() {
        stopNfcProgressAnimation()
        nfcProgressJob = lifecycleScope.launch(Dispatchers.Main) {
            // 70 increments × 140ms = ~9.8s to go from 20 → 90
            var current = binding.pbNfc.progress
            while (current < 90) {
                kotlinx.coroutines.delay(140)
                current++
                binding.pbNfc.progress = current
            }
        }
    }

    private fun stopNfcProgressAnimation() {
        nfcProgressJob?.cancel()
        nfcProgressJob = null
    }

    private fun showNfcScanningScreen() {
        nfcRetryCount = 0
        nfcRetryWatchdogJob?.cancel()
        nfcRetryWatchdogJob = null
        binding.viewFlipper.visibility = android.view.View.VISIBLE
        binding.mainNavHost.visibility = android.view.View.GONE
        binding.viewFlipper.displayedChild = 3

        // Reset NFC screen state
        stopNfcProgressAnimation()
        binding.tvNfcTitle.text = getString(R.string.nfc_card_searching)
        binding.pbNfc.progress = 0
        // Reset inner circle to blue (in case previous attempt turned it green/red)
        binding.nfcCircleInner.background = ContextCompat.getDrawable(this, R.drawable.bg_nfc_circle_inner)
        // Hata durumu artıkları (kırmızı metin, "Yeniden Dene") temizlenir + belge tipi talimatı yazılır
        resetNfcErrorUi()

        updateStepperState(3)
        // NFC ekrani acildiysa MRZ okumasi tamamlanmistir.
        com.verifyblind.mobile.util.FlowTelemetry.reached(com.verifyblind.mobile.util.FlowTelemetry.STEP_MRZ, viewModel.handshakeNonce)
        startNfcPulseAnimation()
        // Bu ekran açıldığında foreground dispatch'i etkinleştir (onResume zaten geçmiş olabilir).
        enableNfcForegroundDispatch()
    }

    private fun showProcessingScreen(status: String, genericMode: Boolean = false, qrMode: Boolean = false) {
        binding.viewFlipper.visibility = android.view.View.VISIBLE
        binding.mainNavHost.visibility = android.view.View.GONE
        binding.viewFlipper.displayedChild = 4
        syncStatusBarIcons()
        binding.tvProcessingTitle.text = status
        when {
            genericMode -> {
                binding.tvProcessingSubtitle.visibility = android.view.View.GONE
                binding.layoutProcessingSteps.visibility = android.view.View.GONE
                binding.cardSecureConn.visibility = android.view.View.GONE
            }
            qrMode -> {
                // QR doğrulamada kart okuma ve yüz adımları yok — sadece sunucu adımı göster
                binding.tvProcessingSubtitle.visibility = android.view.View.VISIBLE
                binding.layoutProcessingSteps.visibility = android.view.View.VISIBLE
                binding.cardStepKartOkundu.visibility = android.view.View.GONE
                binding.cardSecureConn.visibility = android.view.View.VISIBLE
            }
            else -> {
                binding.tvProcessingSubtitle.visibility = android.view.View.VISIBLE
                binding.layoutProcessingSteps.visibility = android.view.View.VISIBLE
                binding.cardStepKartOkundu.visibility = android.view.View.VISIBLE
                binding.cardSecureConn.visibility = android.view.View.VISIBLE
            }
        }
    }

    /**
     * Okuma koptuğunda (kart kaydı/timeout/IO): UYARI ÇIKARMADAN sessizce tekrar dener — en fazla 3 kez.
     * Üçü de başarısızsa ekran-içi hata + "Yeniden Dene" (iOS `RegisterViewModel.retryOrFail` paritesi).
     *
     * iOS yeni bir CoreNFC oturumu açar; Android'de etiket nesnesi ölür, bu yüzden "tekrar" = ekranı
     * okumaya hazır duruma döndürüp foreground dispatch'in kartı yeniden bulmasını beklemek.
     */
    private fun retryNfcOrShowError(e: Exception) {
        // MRZ yanlış okunmuşsa kart yeniden okutmak düzeltmez, üstelik kişi kılıfla uğraşır.
        // Doğru yer kamera ekranı.
        if (e is com.verifyblind.mobile.nfc.PassportReader.NfcAuthException) {
            nfcRetryCount = 0
            AppLog.info("NFC anahtarı tutmadı → MRZ kamerasına dönülüyor", "NFC")
            stopNfcPulseAnimation()
            toast(getString(R.string.mrz_rescan_needed))
            cameraManager.setCameraOverlay(isQr = false)
            binding.viewFlipper.displayedChild = 2
            updateStepperState(2)
            checkCameraPermissionAndStart(isQr = false)
            return
        }
        if (nfcRetryCount < 3) {
            nfcRetryCount++
            // Sessiz tekrar olay DEĞİL, breadcrumb: düzelen okuma gürültüdür (aşağıdaki yorum).
            // Kullanıcı gerçekten hata ekranına düşerse son dal warning gönderir.
            AppLog.info("NFC denemesi başarısız (${e.javaClass.simpleName}) → sessiz tekrar #$nfcRetryCount/3", "NFC")
            binding.tvNfcTitle.text = getString(R.string.nfc_reconnecting)
            binding.tvNfcTitle.setTextColor(ContextCompat.getColor(this, R.color.sv_on_surface))
            binding.pbNfc.progress = 0
            startNfcPulseAnimation()
            armNfcRetryWatchdog()
        } else {
            AppLog.warning("NFC 3 sessiz deneme başarısız → hata ekranı (${e.javaClass.simpleName})", "NFC")
            // Huni sebebi BURADA düşer, sessiz tekrarlarda değil: üç kez yeniden denenip düzelen
            // okuma bir hata değil, gürültüdür. Olay ancak kullanıcı gerçekten duvara toslayınca.
            com.verifyblind.mobile.util.FlowTelemetry.nfcFailed(classifyNfcFailure(e), viewModel.handshakeNonce)
            showNfcReadErrorState()
        }
    }

    /**
     * NFC hatasını sabit kümeye indirger — huni "kart okunamadı"nın HANGİSİ olduğunu ancak böyle
     * ayırt edebilir ve üçü bambaşka düzeltme ister: kartın duruşu, girilen bilgiler, ya da belge.
     *
     * Ayrım PassportReader'da yapılıyor, burada değil: jmrtd hem yanlış MRZ anahtarı hem de kopan
     * aktarım için `CardServiceException` atıyor, dolayısıyla istisna sınıfına bakarak ayırmak
     * MÜMKÜN DEĞİL. Okuyucu hangi çağrının patladığını bildiği için orada sarmalanıyor.
     *
     * `IOException` → `tag_lost`: IsoDep aktarımı sırasında IO hatası pratikte etiketin gitmesi
     * demektir (kart çekildi, alan kesildi, telefon kılıfı araya girdi).
     */
    private fun classifyNfcFailure(e: Throwable): String = when {
        e is com.verifyblind.mobile.nfc.PassportReader.NfcAuthException -> "auth_failed"
        e is com.verifyblind.mobile.nfc.PassportReader.NfcActiveAuthException -> "aa_failed"
        e is android.nfc.TagLostException -> "tag_lost"
        e is java.io.IOException -> "tag_lost"
        else -> "read_error"
    }

    /** Sessiz tekrardan sonra etiket 15sn içinde geri gelmezse hata ekranını aç. */
    private fun armNfcRetryWatchdog() {
        nfcRetryWatchdogJob?.cancel()
        nfcRetryWatchdogJob = lifecycleScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(15_000)
            if (isNfcScanScreenActive) showNfcReadErrorState()
        }
    }

    /** Ekran-içi kurtarılabilir hata: kırmızı daire + `nfc_read_error` + "Yeniden Dene" (iOS ile aynı). */
    private fun showNfcReadErrorState() {
        hadErrorInFlow = true
        nfcRetryWatchdogJob?.cancel()
        nfcRetryWatchdogJob = null
        nfcRetryCount = 0
        viewModel.isNfcOperationActive = false
        stopNfcProgressAnimation()
        stopNfcPulseAnimation()
        binding.pbNfc.progress = 0
        binding.tvNfcTitle.visibility = android.view.View.GONE
        binding.tvNfcDesc.text = getString(R.string.nfc_read_error)
        binding.tvNfcDesc.setTextColor(ContextCompat.getColor(this, R.color.error))
        binding.nfcCircleInner.background = ContextCompat.getDrawable(this, R.drawable.bg_error_circle)
        binding.btnNfcRetry.visibility = android.view.View.VISIBLE
        try {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(android.os.VibrationEffect.createOneShot(200, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(200)
            }
        } catch (e: Exception) { }
    }

    /** Hata durumundan okuma durumuna dönüş (yeni etiket ya da "Yeniden Dene"). */
    private fun resetNfcErrorUi() {
        binding.btnNfcRetry.visibility = android.view.View.GONE
        binding.tvNfcTitle.visibility = android.view.View.VISIBLE
        binding.tvNfcTitle.setTextColor(ContextCompat.getColor(this, R.color.sv_on_surface))
        binding.tvNfcDesc.setTextColor(ContextCompat.getColor(this, R.color.sv_on_surface_variant))
        binding.tvNfcDesc.text = if (viewModel.detectedDocumentType == "PASSPORT") {
            getString(R.string.nfc_passport_instruction)
        } else {
            getString(R.string.nfc_id_instruction)
        }
    }

    // ──────────────────────── Dialogs ────────────────────────

    private var attestationDialog: AlertDialog? = null

    /**
     * Enclave doğrulanamadı. Doğrulama tutmadan hiçbir şey gönderilmez; kişi yeniden dener ya da
     * akışı kapatır. [onCancel] verilmezse açık olan akış kapatılır.
     */
    private fun showAttestationDialog(
        title: String,
        message: String,
        onSuccess: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        attestationDialog?.dismiss()
        attestationDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(getString(R.string.handshake_retry)) { _, _ ->
                toast(getString(R.string.handshake_connecting))
                lifecycleScope.launch {
                    viewModel.ensureHandshake(this@MainActivity)
                    if (viewModel.isHandshakeSuccessful) onSuccess?.invoke()
                    else showHandshakeErrorWarning(onSuccess, onCancel)
                }
            }
            .setNegativeButton(getString(R.string.btn_close)) { _, _ ->
                when {
                    onCancel != null -> onCancel()
                    binding.viewFlipper.visibility != android.view.View.VISIBLE -> Unit
                    currentAddCardStep > 0 -> {
                        cameraManager.stopCamera()
                        hadErrorInFlow = true
                        offerFeedbackThenFinish()
                    }
                    else -> {
                        cameraManager.stopCamera()
                        finishDeepLinkFlowOrUpdateUi()
                    }
                }
            }
            .show()
    }

    /**
     * @param onCancel kullanıcı vazgeçtiğinde (ya da yeniden deneme de başarısız olduğunda) çalışır.
     *   Akışın ORTASINDAN çağrılıyorsa vermek ZORUNLU: aksi halde kullanıcı el sıkışması ölü bir
     *   ekranda (ör. NFC okutma) asılı kalır. Cüzdandan çağıran yollar için gereksiz (null) —
     *   orada zaten cüzdandayız.
     */
    fun showHandshakeErrorWarning(
        onSuccess: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        viewModel.lastAttestationFailure?.let { (title, message) ->
            showAttestationDialog(title, message, onSuccess, onCancel)
            return
        }
        val (title, message) = viewModel.getHandshakeErrorMessage()
        if (title == getString(R.string.security_block_title)) {
            showSecurityBlockDialog(onSuccess)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(getString(R.string.handshake_retry)) { _, _ ->
                toast(getString(R.string.handshake_connecting))
                lifecycleScope.launch {
                    viewModel.performHandshake(this@MainActivity)
                    if (viewModel.isHandshakeSuccessful) {
                        withContext(Dispatchers.Main) { onSuccess?.invoke() }
                    } else if (viewModel.lastAttestationFailure != null) {
                        showHandshakeErrorWarning(onSuccess, onCancel)
                    } else {
                        // Yeniden deneme de tutmadı → akışı kapat; toast tek başına kullanıcıyı
                        // ilerleyemediği bir ekranda bırakıyordu.
                        withContext(Dispatchers.Main) {
                            toast(getString(R.string.handshake_retry_failed))
                            onCancel?.invoke()
                        }
                    }
                }
            }
            .setNegativeButton(getString(R.string.btn_cancel)) { _, _ -> onCancel?.invoke() }
            .setOnCancelListener { onCancel?.invoke() }
            .show()
    }

    /**
     * Sunucunun cihaz bütünlük reddi (DEVICE_ATTESTATION_FAILED).
     *
     * Bu kutu "uygulamayı Play Store'dan indir" DEMEZ ve kullanıcıyı mağazaya YOLLAMAZ.
     * Yükleme kaynağı kapısı [SplashActivity.checkInstallSource]'ta ve Play dışından kurulmuş
     * bir uygulama buraya kadar gelemez — ana ekranı gören herkesin uygulaması zaten
     * `com.android.vending`'den kurulmuştur. Reddin gerçek sebebi Google'ın cihaz
     * doğrulaması: Play Integrity verdict'i boş dönüyor (sertifikasız cihaz, klonlanmış
     * profil, bozuk/eski Play Hizmetleri...). Mağazaya yönlendiren eski metin kullanıcıyı
     * hiçbir şeyi değiştirmeyen bir kur-kaldır turuna sokuyordu.
     *
     * Uygulamayı da kapatmaz: doğrulama dışındaki ekranlar (demo, ayarlar, yardım) çalışır.
     */
    private fun showSecurityBlockDialog(onSuccess: (() -> Unit)? = null) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.security_block_title))
            .setMessage(getString(R.string.security_block_message))
            .setPositiveButton(getString(R.string.handshake_retry)) { _, _ ->
                toast(getString(R.string.handshake_connecting))
                lifecycleScope.launch {
                    viewModel.performHandshake(this@MainActivity)
                    if (viewModel.isHandshakeSuccessful) {
                        withContext(Dispatchers.Main) { onSuccess?.invoke() }
                    } else if (viewModel.lastAttestationFailure != null) {
                        showHandshakeErrorWarning(onSuccess)
                    } else {
                        withContext(Dispatchers.Main) { toast(getString(R.string.handshake_retry_failed)) }
                    }
                }
            }
            .setNegativeButton(getString(R.string.btn_close), null)
            .show()
    }

    /** Sözleşme, aydınlatma ve biyometrik rıza AYRI beyanlardır (KVKK Kurulu 2026/347). */
    private fun updateCardAddStartButton() {
        val ready = viewModel.isDemoMode || (binding.cbTermsCardAdd.isChecked &&
            binding.cbKvkkConsentCardAdd.isChecked && binding.cbBiometricCardAdd.isChecked)
        binding.btnStartCardAdd.isEnabled = ready
        binding.btnStartCardAdd.alpha = if (ready) 1.0f else 0.5f
    }

    private fun setupKvkkCardAddSection() {
        listOf(binding.cbTermsCardAdd, binding.cbKvkkConsentCardAdd, binding.cbBiometricCardAdd).forEach {
            it.isChecked = false
            it.setOnCheckedChangeListener { _, _ -> updateCardAddStartButton() }
        }
        updateCardAddStartButton()

        binding.tvTermsCardAdd.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://verifyblind.com/terms")))
            } catch (e: Exception) {
                AppLog.warning("Kullanım şartları bağlantısı açılamadı", throwable = e)
            }
        }
        binding.tvBiometricCardAdd.setOnClickListener {
            showPrivacyNoticeDialog(getString(R.string.biometric_consent_body))
        }

        val label = getString(R.string.read_privacy_notice)
        val spannable = android.text.SpannableString(label).apply {
            setSpan(android.text.style.UnderlineSpan(), 0, label.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.tvPrivacyNoticeCardAdd.text = spannable
        binding.tvPrivacyNoticeCardAdd.setOnClickListener {
            fetchAndShowPrivacyNoticeCardAdd()
        }
    }

    private fun fetchAndShowPrivacyNoticeCardAdd() {
        lifecycleScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    RetrofitClient.api.getPrivacyNotice(format = "text")
                }
                val text = if (response.isSuccessful && response.body()?.has("text") == true) {
                    response.body()!!.get("text").asString
                } else {
                    getString(R.string.privacy_notice_load_error)
                }
                showPrivacyNoticeDialog(text)
            } catch (e: Exception) {
                showPrivacyNoticeDialog(getString(R.string.privacy_notice_load_failed))
            }
        }
    }

    private fun showPrivacyNoticeDialog(content: String) {
        val dp = resources.displayMetrics.density
        val scrollView = android.widget.ScrollView(this)
        val tv = android.widget.TextView(this).apply {
            text = content
            textSize = 13f
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.sv_on_surface))
        }
        scrollView.addView(tv)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.privacy_notice_title))
            .setView(scrollView)
            .setPositiveButton(getString(R.string.btn_close), null)
            .show()
    }

    private fun showHowItWorksDialog() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.how_it_works_title))
            .setMessage(getString(R.string.how_it_works_desc))
            .setPositiveButton(getString(R.string.common_ok), null)
            .show()
    }

    private fun showForceUpdateDialog(storeUrl: String) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.force_update_title))
            .setMessage(getString(R.string.force_update_message))
            .setPositiveButton(getString(R.string.force_update_btn)) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(storeUrl)))
                } catch (e: Exception) {
                    AppLog.warning("Uygulama mağazası açılamadı: ${e.message}", "VerifyBlind", e)
                }
                finishAffinity()
            }
            .setCancelable(false)
            .show()
    }

    // ──────────────────────── Biometric Auth ────────────────────────

    private fun checkBiometricLogin() {
        val prefs = getSharedPreferences("user_prefs", MODE_PRIVATE)
        val isBiometricEnabled = prefs.getBoolean("biometric_enabled", false)

        if (isBiometricEnabled && !isAuthenticated &&
            !viewModel.isNfcOperationActive && !viewModel.isCryptoOperationActive &&
            !viewModel.isCloudOperationActive
        ) {
            binding.layoutAppLock.visibility = android.view.View.VISIBLE
            // "Kilidi Aç" HER ZAMAN görünür.
            //
            // Eskiden GONE'du ve yalnızca istem HATA verince (onError) görünür
            // hâle geliyordu. Yani ekrandaki tek çıkış yolu, gelmeyebilecek bir
            // geri çağrıya bağlıydı. İstem hiç açılmazsa — cihazda görüldü:
            // demo kaydının parmak izinden hemen sonra — kullanıcı "VerifyBlind
            // Kilitli" ekranında hiçbir düğme olmadan kalıyor ve uygulamayı
            // kapatmaktan başka bir şey yapamıyor.
            //
            // İstem açıldığında düğme zaten onun arkasında kalır, yani görünür
            // bırakmanın bir maliyeti yok; açılmazsa kullanıcının elinde
            // tekrar deneyecek bir şey oluyor.
            binding.btnUnlock.visibility = android.view.View.VISIBLE
            binding.mainNavHost.visibility = android.view.View.GONE

            binding.viewFlipper.visibility = android.view.View.GONE

            BiometricHelper.authenticate(this,
                onSuccess = {
                    isAuthenticated = true
                    runOnUiThread {
                        binding.layoutAppLock.visibility = android.view.View.GONE
                        binding.mainNavHost.visibility = android.view.View.VISIBLE
                        updateUiState()
                    }
                },
                onError = {
                    // Düğme zaten görünür (bkz. yukarıdaki not); burada yapılacak
                    // tek şey oturumu doğrulanmamış saymak.
                    isAuthenticated = false
                }
            )
        } else {
            if (!isBiometricEnabled) {
                binding.layoutAppLock.visibility = android.view.View.GONE
            }
        }
    }

    // ──────────────────────── Ticket ────────────────────────

    /**
     * Kartı siler. [deleteHistory] true ise o karta ait TÜM işlem geçmişi de silinir.
     *
     * Neden seçenek: geçmiş normalde kart silinince DURUR — yalnızca liste cardId ile filtrelendiği
     * için görünmez olur ve aynı kart tekrar eklenince geri gelir. Bu bilinçli bir tasarım (bulut
     * restore modelinin tamamı buna dayanır) ama silmek isteyen kullanıcı için "gizlendi ≠ silindi"
     * yanılgısı yaratıyordu. Artık kullanıcı açıkça seçiyor.
     *
     * Silme SERT'tir (tombstone DEĞİL): sürekli bulut senkronu kaldırılıp manuel Yedekle/Geri Yükle
     * modeline geçildi, silinen satır yerelde kalıcı olarak gider. deleteHistory seçilirse
     * DELETED_CARD kaydı da EKLENMEZ — aksi halde o kayıt aynı cardId ile geride kalır ve kart
     * tekrar eklenince yeniden görünürdü.
     */
    fun deleteTicket(deleteHistory: Boolean = false) {
        BiometricHelper.authenticate(this,
            onSuccess = {
                val pid = com.verifyblind.mobile.util.SecureStore.getPersonId(this) ?: ""
                val cid = com.verifyblind.mobile.util.SecureStore.getCardId(this) ?: ""
                viewModel.clearTicket()
                // Keystore'daki RSA kullanıcı anahtarı da yok edilir (iOS `WalletView.removeIdentity`
                // paritesi). Bırakılırsa aynı cihazda silinip yeniden eklenen kimlik sunucuya AYNI
                // public key'i sunar ve iki ayrı kayıt birbirine bağlanabilir hâle gelir.
                try { CryptoUtils.deleteKey() } catch (e: Exception) {
                    AppLog.warning("Kart silinirken kullanıcı anahtarı silinemedi", "Wallet", e)
                }
                toast(getString(
                    if (deleteHistory) R.string.card_and_history_deleted_toast
                    else R.string.card_deleted_toast
                ))
                updateUiState()
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    if (deleteHistory && cid.isNotEmpty()) {
                        historyRepository.deleteByCardId(cid)
                    } else {
                        historyRepository.insert(
                            title = getString(R.string.history_card_deleted_title),
                            description = getString(R.string.history_card_deleted_desc),
                            status = 1,
                            actionType = com.verifyblind.mobile.data.HistoryAction.DELETED_CARD,
                            nonce = java.util.UUID.randomUUID().toString(),
                            personId = pid,
                            cardId = cid
                        )
                    }
                }
            },
            onError = { toast(getString(R.string.operation_cancelled)) }
        )
    }

    /**
     * Bulut (Drive/Dropbox) OAuth akışının uygulama kilidini bastırmasını açar/kapatır.
     * `BackupFragment` sarmalayıcısı kullanır — bkz. [MainViewModel.isCloudOperationActive].
     */
    fun setCloudOperationActive(active: Boolean) {
        viewModel.isCloudOperationActive = active
        // Bastırma sırasında ekran zaten açıktı; dönüşte oturumu düşürmeden devam edebilmek için
        // kimliklenmiş sayılmaya devam eder.
        if (active) isAuthenticated = true
    }

    /**
     * Kartı cüzdandan kaldırır (biometric gerektirmez — çağıran zaten onay almış).
     *
     * Rıza geri çekme yolu buradan geçer; kimlik gerçekten gidiyor demektir, bu yüzden
     * [deleteTicket] ile aynı şekilde Keystore anahtarı da yok edilir (iOS
     * `HistoryViewModel.withdrawRegistration` paritesi).
     */
    fun clearCard() {
        viewModel.clearTicket()
        try { CryptoUtils.deleteKey() } catch (e: Exception) {
            AppLog.warning("Rıza geri çekilirken kullanıcı anahtarı silinemedi", "History", e)
        }
        updateUiState()
    }

    // ──────────────────────── Helpers ────────────────────────

    /**
     * Bir login akışını sonlandırır.
     * - status != "success" ise ve aktif bir login nonce'u varsa iptal eder (Item 3b) → partner poll'u
     *   anında "cancelled" alır, "lütfen bekleyiniz"de takılmaz.
     * - Deeplink akışıysa partner uygulamasına geri döner (kayıtlı şemayla doğrulanmış return URL) ve
     *   uygulamayı kapatır; değilse cüzdana döner.
     */
    private fun finishDeepLinkFlowOrUpdateUi(
        isDeepLink: Boolean = viewModel.isDeepLinkFlow,
        status: String = "cancelled"
    ) {
        // Akış (giriş ya da kayıt) kapanıyor → kilit bastırması da kapanmalı; aksi halde ShowMessageAndFinish
        // ile biten hata yollarında bayrak takılı kalıyordu (bkz. clearFlowLockSuppression).
        clearFlowLockSuppression()
        if (status != "success") {
            val nonce = viewModel.activeLoginNonce
            if (!nonce.isNullOrEmpty()) {
                lifecycleScope.launch(Dispatchers.IO) { viewModel.cancelQrNonce(nonce) }
            }
        }

        if (isDeepLink) openPartnerReturnIfValid(status)

        viewModel.returnUrl = null
        viewModel.partnerAppReturnScheme = null
        viewModel.activeLoginNonce = null

        if (isDeepLink) {
            finishAndRemoveTask()
        } else {
            updateUiState()
        }
    }

    /**
     * App-to-app "geri dönüş": deeplink'teki return URL'in şeması partner'ın kayıtlı app_return_scheme'i
     * ile eşleşirse (fail-closed → açık-yönlendirme önlemi) return URL'i nonce+status ile açar.
     * Kayıtlı şema yoksa/uyuşmazsa hiçbir şey açılmaz.
     */
    private fun openPartnerReturnIfValid(status: String): Boolean {
        val ret = viewModel.returnUrl?.takeIf { it.isNotBlank() } ?: return false
        val registered = viewModel.partnerAppReturnScheme?.takeIf { it.isNotBlank() } ?: return false
        val nonce = viewModel.activeLoginNonce
        return try {
            val uri = android.net.Uri.parse(ret)
            val scheme = uri.scheme
            if (scheme.isNullOrEmpty() || !scheme.equals(registered, ignoreCase = true)) {
                // Koruma doğru çalıştı (fail-closed): kod arızası değil, partnerin kayıtlı şeması
                // ile gönderdiği return URL uyuşmuyor → warning (VERIFYBLIND-ANDROID-1X).
                AppLog.warning("Return şeması kayıtlı şemayla uyuşmuyor: '$scheme' != '$registered' — açılmadı")
                return false
            }
            val outUri = uri.buildUpon().apply {
                if (!nonce.isNullOrEmpty()) appendQueryParameter("nonce", nonce)
                appendQueryParameter("status", status)
            }.build()
            startActivity(Intent(Intent.ACTION_VIEW, outUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        } catch (e: Exception) {
            // Partner uygulaması kurulu değilse ActivityNotFound gelir — çevresel, arıza değil.
            AppLog.failure("Return URL açılamadı", throwable = e)
            false
        }
    }

    private fun toast(msg: String) {
        lifecycleScope.launch(Dispatchers.Main) {
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // ──────────────────────── Public Accessors for Fragments ────────────────────────

    // These properties are accessed by fragments (e.g. WalletFragment)
    val signedTicketJson: String?
        get() = viewModel.signedTicketJson

    val isHandshakeSuccessful: Boolean
        get() = viewModel.isHandshakeSuccessful

    val isHandshaking: Boolean
        get() = viewModel.isHandshaking

    val isHandshakeFailed: Boolean
        get() = viewModel.isHandshakeFailed


    /** Logoya uzun basma ile demo düğmesini bu oturum için açar. */

}
