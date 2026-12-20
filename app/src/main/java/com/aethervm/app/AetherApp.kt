package com.aethervm.app

import android.app.Application
import com.aethervm.app.core.storage.VmRepository

class AetherApp : Application() {
    lateinit var vmRepository: VmRepository
        private set

    override fun onCreate() {
        super.onCreate()
        vmRepository = VmRepository(this)
    }
}
