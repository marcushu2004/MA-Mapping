package com.marcus.kmmapper

import android.app.Application
import com.marcus.kmmapper.core.MapperCore

class MapperApp : Application() {
    override fun onCreate() {
        super.onCreate()
        MapperCore.init(this)
    }
}
