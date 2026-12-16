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

class AppFrameViewModel (
    private val sessionRepository: SessionRepository,
    private val viewModelScope: CoroutineScope
): ViewModel() {

    private val _currencyConverterState = MutableStateFlow(CurrencyConverterState())
    val currencyConverterState = _currencyConverterState.asStateFlow()

    private val _contentState = MutableStateFlow(ContentState.CAMERA)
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
                    // TODO Pass this logic on to the child views
//                    _capturedImageState.let {
//                        _overlays.update { refreshData(it) }
//                    }
                }
            }
        }
    }

    fun setContentState(contentState: ContentState) {
        _contentState.value = contentState
    }

    fun swapCurrencies() {
        sessionRepository.swapCurrency()
    }
}

enum class ContentState {
    CALCULATOR, CAMERA
}