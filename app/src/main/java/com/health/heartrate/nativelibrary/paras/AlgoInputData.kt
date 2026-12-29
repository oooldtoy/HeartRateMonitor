package com.health.heartrate.nativelibrary.paras

import androidx.annotation.Keep

@Keep
class AlgoInputData {
    var accTimeStampMs: Long = 0L
    var gyroTimeStampMs: Long = 0L
    var xAcc: Double = 0.0
    var xGyro: Double = 0.0
    var yAcc: Double = 0.0
    var yGyro: Double = 0.0
    var zAcc: Double = 0.0
    var zGyro: Double = 0.0
}
