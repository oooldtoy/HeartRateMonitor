package com.health.heartrate.nativelibrary

import androidx.annotation.Keep
import com.health.heartrate.nativelibrary.paras.AlgoInputData
import com.health.heartrate.nativelibrary.paras.AlgoOutputData

@Keep
class NativeLib {
    external fun heartRateCalculate(algoInputData: AlgoInputData, algoOutputData: AlgoOutputData): Int

    external fun heartRateReset(): Int

    companion object {
        init {
            System.loadLibrary("measure")
        }
    }
}
