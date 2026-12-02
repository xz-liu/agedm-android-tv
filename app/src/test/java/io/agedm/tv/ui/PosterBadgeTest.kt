package io.agedm.tv.ui

import android.os.Looper
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.agedm.tv.AgeTvApplication
import io.agedm.tv.R
import io.agedm.tv.data.AnimeCard
import io.agedm.tv.data.FirstEpisodeStatus
import io.agedm.tv.ui.adapter.PosterCardAdapter
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = AgeTvApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class PosterBadgeTest {
    @Test fun cachedBadgeFollowsTheBoundPosterAndNeverBlocksOpening() {
        val app = RuntimeEnvironment.getApplication() as AgeTvApplication
        runBlocking {
            app.ageRepository.posterAvailability.recordPlayback(1, FirstEpisodeStatus.REACHABLE)
            app.ageRepository.posterAvailability.recordPlayback(2, FirstEpisodeStatus.UNKNOWN)
            app.ageRepository.posterAvailability.recordPlayback(3, FirstEpisodeStatus.UNREACHABLE)
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.setTheme(R.style.Theme_AgeTv)
            var opened = 0L
            val posters = PosterCardAdapter { opened = it.animeId }.apply { prefetchScores = false }
            val recycler = RecyclerView(activity).apply {
                layoutManager = GridLayoutManager(activity, 4)
                itemAnimator = null
                adapter = posters
            }
            activity.setContentView(recycler)
            val looper = shadowOf(Looper.getMainLooper())
            fun verify(id: Long, expected: Int?) {
                posters.submitList(listOf(AnimeCard(id, "动画$id", "")))
                val deadline = System.nanoTime() + 5_000_000_000L
                while (System.nanoTime() < deadline) {
                    looper.idleFor(Duration.ofMillis(125))
                    val holder = recycler.findViewHolderForItemId(id)
                    val badge = holder?.itemView?.findViewById<TextView>(R.id.availabilityBadge)
                    val correct = if (expected == null) badge?.visibility == android.view.View.GONE
                        else badge?.isShown == true && badge.text == activity.getString(expected)
                    if (holder != null && correct) {
                        holder.itemView.performClick()
                        assertEquals(id, opened)
                        return
                    }
                    Thread.sleep(10)
                }
                fail("No matching visible badge on poster $id")
            }
            verify(1, R.string.first_episode_reachable)
            verify(2, null)
            verify(3, R.string.first_episode_unreachable)
            verify(4, null)
        } finally { controller.pause().stop().destroy() }
    }
}
