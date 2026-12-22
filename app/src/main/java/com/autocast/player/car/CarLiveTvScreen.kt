package com.autocast.player.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.autocast.player.R
import com.autocast.player.core.CarCastController
import com.autocast.player.tv.TvChannelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Native Android Auto ListTemplate screen allowing the user to pick and start
 * any saved Live TV channel directly from the car display (favorites first).
 */
class CarLiveTvScreen(carContext: CarContext) : Screen(carContext) {

    private var screenScope: CoroutineScope? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                screenScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope ->
                    scope.launch {
                        combine(
                            TvChannelRepository.channels,
                            TvChannelRepository.favoriteIds
                        ) { channels, favs -> channels.size to favs.size }
                            .collect { invalidate() }
                    }
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                screenScope?.cancel()
                screenScope = null
            }
        })
    }

    override fun onGetTemplate(): Template {
        val channels = TvChannelRepository.channels.value
        val favIds = TvChannelRepository.favoriteIds.value
        val activeChannelId = CarCastController.state.value.activeChannelId

        val sorted = channels.sortedByDescending { favIds.contains(it.id) }
        val maxItems = runCatching {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6).coerceAtLeast(1)

        val listBuilder = ItemList.Builder()
            .setNoItemsMessage(carContext.getString(R.string.empty_channels_title))

        sorted.take(maxItems).forEach { channel ->
            val isFav = favIds.contains(channel.id)
            val isCurrent = channel.id == activeChannelId
            val titlePrefix = if (isFav) "★ " else ""
            val subtitle = buildString {
                append(channel.category)
                if (isCurrent) {
                    append(" · ")
                    append(carContext.getString(R.string.badge_live))
                }
            }
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("$titlePrefix${channel.name}")
                    .addText(subtitle)
                    .setOnClickListener {
                        CarCastController.playLiveChannel(channel)
                        screenManager.pop()
                    }
                    .build()
            )
        }

        return ListTemplate.Builder()
            .setTitle(carContext.getString(R.string.nav_live_tv))
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()
    }
}
