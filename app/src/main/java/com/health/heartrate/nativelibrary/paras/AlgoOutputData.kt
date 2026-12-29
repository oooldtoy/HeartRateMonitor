package com.health.heartrate.nativelibrary.paras

import androidx.annotation.Keep

@Keep
class AlgoOutputData {
    var heartRate: Int = 0
    var hrConfidence: Int = 0
    var motionStatus: Int = 0
    var warnStatus: Int = 0
}
