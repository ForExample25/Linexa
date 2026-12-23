package com.fem.linexa.ui.screens.intro

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fem.linexa.domain.onboarding.IntroGate
import com.fem.linexa.domain.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owns the first-run gate. The screen itself is presentation only; this class
 * answers *whether* it is shown and writes the one persisted bit when it is
 * finished.
 *
 * The flag is read synchronously for the first frame (`currentIntroSeen`), so a
 * launch that has never completed the Intro never flashes Home under the
 * overlay for a frame. The observed copy keeps the gate live if anything else
 * ever writes the flag.
 */
@HiltViewModel
class IntroViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    private val outcome = IntroGate.decide(
        introSeen = settingsRepository.currentIntroSeen()
    )

    private val _visible = MutableStateFlow(outcome == IntroGate.Outcome.SHOW)

    /** True while the Intro overlay is on screen. */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    init {
        viewModelScope.launch {
            settingsRepository.observeIntroSeen().collect { seen ->
                if (seen) _visible.value = false
            }
        }
    }

    /**
     * The user finished (or deliberately skipped) the Intro. Hides immediately
     * and persists in the background — a slow preference write must not delay
     * the transition into the app.
     */
    fun completeIntro() {
        _visible.value = false
        viewModelScope.launch { settingsRepository.setIntroSeen(true) }
    }
}
