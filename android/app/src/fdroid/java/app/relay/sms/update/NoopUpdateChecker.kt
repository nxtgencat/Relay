package app.relay.sms.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * F-Droid flavor checker (M6 Task 3): F-Droid builds must not self-update
 * (F-Droid policy — the store owns updates). Always [UpdateUiState.Unsupported];
 * the Settings UI shows "Updates via F-Droid" with the button disabled.
 */
class NoopUpdateChecker : UpdateChecker {
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Unsupported)
    override val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    override suspend fun checkNow() = Unit

    override suspend fun downloadAndInstall() = Unit
}
