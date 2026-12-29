package com.cc.libackupnext.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainViewModelTest {
    @Test
    fun silentRefreshSkippedOnlyWhileOperationRunning() {
        assertTrue(MainViewModel.shouldSkipListLoad(silent = true, operationRunning = true))
        assertFalse(MainViewModel.shouldSkipListLoad(silent = true, operationRunning = false))
        assertFalse(MainViewModel.shouldSkipListLoad(silent = false, operationRunning = true))
        assertFalse(MainViewModel.shouldSkipListLoad(silent = false, operationRunning = false))
    }
}
