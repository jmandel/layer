package dev.mandel.layer.pods.ui

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalMaterial3Api::class)
class PullStateTest {
    private class FakePullState(
        override var distanceFraction: Float = 1.3f,
    ) : PullToRefreshState {
        var animateToThresholdCalls = 0
        var animateToHiddenCalls = 0
        override var isAnimating: Boolean = false

        override suspend fun animateToThreshold() {
            animateToThresholdCalls++
            distanceFraction = 1f
        }

        override suspend fun animateToHidden() {
            animateToHiddenCalls++
            isAnimating = true
            yield()
            distanceFraction = 0f
            isAnimating = false
        }

        override suspend fun snapTo(targetValue: Float) {
            distanceFraction = targetValue
        }
    }

    @Test fun releaseRetractsWithoutBlockingOnRefresh() {
        val fake = FakePullState(distanceFraction = 1.3f)
        runBlocking {
            val state = RetractingPullState(fake, this)
            state.animateToThreshold()
            // Returned before the retract coroutine completed so Material3 calls onRefresh() immediately.
            assertEquals(1.3f, fake.distanceFraction, 0f)
            assertEquals(0, fake.animateToThresholdCalls)
        }
        // Once the launched coroutine completes, the pull indicator is fully retracted (never pinned at 1.0f).
        assertEquals(0f, fake.distanceFraction, 0f)
        assertEquals(1, fake.animateToHiddenCalls)
        assertFalse(fake.isAnimating)
    }

    @Test fun directHideAndSnapDelegateToInnerState() {
        val fake = FakePullState(distanceFraction = 0.8f)
        runBlocking {
            val state = RetractingPullState(fake, this)
            state.snapTo(0.5f)
            assertEquals(0.5f, state.distanceFraction, 0f)
            state.animateToHidden()
            assertEquals(0f, state.distanceFraction, 0f)
            assertEquals(1, fake.animateToHiddenCalls)
        }
    }
}
