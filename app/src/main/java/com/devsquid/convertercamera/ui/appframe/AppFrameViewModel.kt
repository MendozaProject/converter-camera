package com.devsquid.convertercamera.ui.appframe

import androidx.lifecycle.ViewModel
import com.devsquid.convertercamera.database.SessionRepository
import com.devsquid.convertercamera.ui.CurrencyListItemData
import com.devsquid.convertercamera.ui.camera.CameraViewModel.CurrencyConverterState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel for the app frame that hosts the camera and calculator content. Owns the selected
 * currency pair and which content is shown.
 *
 * @param sessionRepository Source of the selected currencies; also used to swap them.
 * @param viewModelScope Scope the currency observation runs in.
 */
class AppFrameViewModel (
    private val sessionRepository: SessionRepository,
    viewModelScope: CoroutineScope
): ViewModel() {

    private val _currencyConverterState = MutableStateFlow(CurrencyConverterState())

    /** The selected source and target currencies; updated whenever the session changes. */
    val currencyConverterState = _currencyConverterState.asStateFlow()

    private val _contentState = MutableStateFlow(ContentState.CAMERA)

    /** The content currently shown in the frame. Starts as [ContentState.CAMERA]. */
    val contentState = _contentState.asStateFlow()


    init {
        viewModelScope.launch {
            sessionRepository.currencyDataState.collect { state ->
                if (state?.fromCurrencyData != null && state.toCurrencyData != null) {
                    _currencyConverterState.update {
                        CurrencyConverterState(
                            fromCurrency = CurrencyListItemData(
                                isoCode = state.fromCurrencyData.isoCode,
                                name = state.fromCurrencyData.name,
                                currencySymbol = state.fromCurrencyData.symbol,
                            ),
                            toCurrencyData = CurrencyListItemData(
                                isoCode = state.toCurrencyData.isoCode,
                                name = state.toCurrencyData.name,
                                currencySymbol = state.toCurrencyData.symbol
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * Sets the current state of the App Frame content
     *
     * @param contentState  the content to display, Calculator or Camera
     */
    fun setContentState(contentState: ContentState) {
        _contentState.value = contentState
    }

    /**
     * Swaps the active convert from and convert to currencies
     */
    fun swapCurrencies() {
        sessionRepository.swapCurrency()
    }
}

/** The content the app frame can show. */
enum class ContentState {
    CALCULATOR, CAMERA
}