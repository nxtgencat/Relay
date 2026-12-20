package app.relay.sms.ui

import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.PairingPayload
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.ui.pairing.PairingErrorKind
import app.relay.sms.ui.pairing.PairingUiState
import app.relay.sms.ui.pairing.PairingViewModel
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PairingViewModelTest {
    private lateinit var prefs: PrefsStore
    private lateinit var api: FakePairingApi
    private var postPairedCalls = 0
    private var lastBaseUrl: String? = null

    private val payload = PairingPayload(
        serverUrl = "https://relay.example",
        pairingId = "pair_test_123",
        secret = "test-secret-for-sas-vector",
    )

    private fun vm() = PairingViewModel(
        apiFactory = { baseUrl -> lastBaseUrl = baseUrl; api },
        prefsStore = prefs,
        sealer = { plain -> "SEALED:$plain" },
        deviceInfoProvider = {
            PairingCompleteRequest(
                deviceName = "Pixel 8",
                model = "Pixel 8",
                androidVersion = "16 (SDK 36)",
                appVersion = "0.1.0",
                sims = emptyList(),
            )
        },
        postPairing = { postPairedCalls++ },
        dispatcher = UnconfinedTestDispatcher(),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        prefs = PrefsStore(fakePreferencesDataStore())
        api = FakePairingApi()
        postPairedCalls = 0
        lastBaseUrl = null
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun happyPath_step1ShowsFrozenSasVector_confirmStoresSealedCredAndStartsGateway() = runBlocking {
        val vm = vm()
        vm.submit(payload)

        val awaiting = vm.state.value as PairingUiState.AwaitingSas
        assertEquals("334709", awaiting.sasCode)
        assertEquals("https://relay.example", lastBaseUrl)
        assertEquals("test-secret-for-sas-vector", api.lastCompleteSecret)

        vm.confirmSas()

        val done = vm.state.value as PairingUiState.Done
        assertEquals("dev_123456789", done.deviceId)
        assertEquals("334709", api.lastConfirmCode)
        assertEquals("SEALED:rt_dev_secret_cred", prefs.credentialEnc.first())
        assertEquals("dev_123456789", prefs.deviceId.first())
        assertEquals("https://relay.example", prefs.serverUrl.first())
        assertEquals(1, postPairedCalls)
    }

    @Test
    fun enableLanModeAndSubmit_setsLanModeBeforeStep1ApiCall() = runBlocking {
        // The fake API records the persisted LAN flag at call time: the
        // write must land BEFORE step 1 runs (cleartext policy reads it).
        var lanModeAtApiCall: Boolean? = null
        api.completeHandler = {
            lanModeAtApiCall = prefs.lanMode.first()
            app.relay.sms.core.PairingCompleteResponse(sasRequired = true)
        }
        val vm = vm()
        val httpPayload = payload.copy(serverUrl = "http://192.168.1.10:8080")

        vm.enableLanModeAndSubmit(httpPayload)

        assertEquals(true, lanModeAtApiCall)
        assertTrue(prefs.lanMode.first())
        assertTrue(vm.state.value is PairingUiState.AwaitingSas)
    }

    @Test
    fun scannedPayload_parsedAndSubmitted() {
        val vm = vm()
        vm.onPayloadScanned(
            "relay://pair?v=1&server=https%3A%2F%2Frelay.example&pairing_id=pair_test_123&secret=test-secret-for-sas-vector",
        )
        val awaiting = vm.state.value as PairingUiState.AwaitingSas
        assertEquals("334709", awaiting.sasCode)
    }

    @Test
    fun invalidQrPayload_errorNoApiCallNoCred() {
        val vm = vm()
        vm.onPayloadScanned("not-a-relay-payload")
        val error = vm.state.value as PairingUiState.Error
        assertEquals(PairingErrorKind.INVALID_PAYLOAD, error.kind)
        assertEquals(0, api.completeCalls)
    }

    @Test
    fun wrongExpiredSecret_step1PairingInvalid_noCredStored() = runBlocking {
        api.completeHandler = { throw app.relay.sms.connection.net.ApiError.Unauthorized401("pairing_invalid") }
        val vm = vm()
        vm.submit(payload)

        val error = vm.state.value as PairingUiState.Error
        assertEquals(PairingErrorKind.PAIRING_INVALID, error.kind)
        assertNull(prefs.credentialEnc.first())
        assertEquals(0, postPairedCalls)
    }

    @Test
    fun networkError_retryResubmitsStep1() {
        api.completeHandler = { throw app.relay.sms.connection.net.ApiError.Network(IOException("down")) }
        val vm = vm()
        vm.submit(payload)
        var error = vm.state.value as PairingUiState.Error
        assertEquals(PairingErrorKind.NETWORK, error.kind)
        assertTrue(error.retryable)

        api.completeHandler = { app.relay.sms.core.PairingCompleteResponse(sasRequired = true) }
        vm.retry()
        assertTrue(vm.state.value is PairingUiState.AwaitingSas)
        assertEquals(2, api.completeCalls)
    }

    @Test
    fun sasMismatchConfirm_staysOnSasScreenNoCred() = runBlocking {
        api.confirmHandler = { throw app.relay.sms.connection.net.ApiError.Unauthorized401("pairing_invalid") }
        val vm = vm()
        vm.submit(payload)

        vm.confirmSas()

        val awaiting = vm.state.value as PairingUiState.AwaitingSas
        assertEquals(PairingErrorKind.SAS_MISMATCH, awaiting.error)
        assertNull(prefs.credentialEnc.first())
        assertEquals(0, postPairedCalls)
    }

    @Test
    fun manualSubmit_blankFields_validationError() {
        val vm = vm()
        vm.submitManual(serverUrl = "", pairingId = "p1", secret = "s")
        val error = vm.state.value as PairingUiState.Error
        assertEquals(PairingErrorKind.INVALID_PAYLOAD, error.kind)
        assertEquals(0, api.completeCalls)
    }
}
