package org.mvplugins.multiverse.core.listeners

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.core.TestWithMockBukkit
import org.mvplugins.multiverse.core.config.CoreConfig
import org.mvplugins.multiverse.core.dynamiclistener.DynamicListener
import org.mvplugins.multiverse.core.dynamiclistener.DynamicListenerRegistration
import org.mvplugins.multiverse.core.dynamiclistener.EventPriorityMapper
import org.mvplugins.multiverse.core.teleportation.TeleportQueue
import org.mvplugins.multiverse.core.world.LoadedMultiverseWorld
import org.mvplugins.multiverse.core.world.WorldManager
import org.mvplugins.multiverse.core.world.options.CreateWorldOptions
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntryFeeTest : TestWithMockBukkit() {

    private lateinit var player: PlayerMock
    private lateinit var world: LoadedMultiverseWorld
    private lateinit var location: Location

    @BeforeTest
    fun setUpEntryFeeTest() {
        val config = requireNotNull(serviceLocator.getActiveService(CoreConfig::class.java))
        config.teleportIntercept = true
        config.enforceAccess = false

        player = server.addPlayer()
        player.inventory.setItem(0, ItemStack(Material.DIAMOND, 2))

        val worldManager = requireNotNull(serviceLocator.getActiveService(WorldManager::class.java))
        world = worldManager.createWorld(CreateWorldOptions.worldName("world2")).get()
        world.setEntryFeeEnabled(true).get()
        world.setCurrency(Material.DIAMOND).get()
        world.setPrice(2.0).get()
        location = Location(server.getWorld("world2"), 0.0, 5.0, 0.0)

    }

    @Test
    fun `Entry fee is collected after other plugins handled the teleport`() {
        var balanceBeforeMonitor = -1
        onTeleport(EventPriority.HIGHEST) { balanceBeforeMonitor = diamonds() }

        assertTrue(player.teleport(location))
        assertEquals(2, balanceBeforeMonitor)
        assertEquals(0, diamonds())
    }

    @Test
    fun `Cancelled teleport does not charge the entry fee`() {
        onTeleport(EventPriority.HIGHEST) { it.isCancelled = true }

        assertFalse(player.teleport(location))
        assertEquals("world", player.world.name)
        assertEquals(2, diamonds())
    }

    @Test
    fun `Cancelled teleport does not pay out a negative entry fee`() {
        world.setPrice(-2.0).get()
        onTeleport(EventPriority.HIGHEST) { it.isCancelled = true }

        assertFalse(player.teleport(location))
        assertEquals(2, diamonds())
    }

    @Test
    fun `Successful teleport pays out a negative entry fee`() {
        world.setPrice(-2.0).get()

        assertTrue(player.teleport(location))
        assertEquals(4, diamonds())
    }

    @Test
    fun `Redirected teleport does not charge the entry fee of the original world`() {
        onTeleport(EventPriority.HIGHEST) { it.to = Location(player.world, 5.0, 5.0, 5.0) }

        assertTrue(player.teleport(location))
        assertEquals("world", player.world.name)
        assertEquals(2, diamonds())
    }

    @Test
    fun `Entry fee is charged to the player who initiated the teleport`() {
        val payer = server.addPlayer()
        payer.inventory.setItem(0, ItemStack(Material.DIAMOND, 2))
        requireNotNull(serviceLocator.getActiveService(TeleportQueue::class.java)).addToQueue(payer, player)

        assertTrue(player.teleport(location))
        assertEquals(0, diamonds(payer))
        assertEquals(2, diamonds())
    }

    @Test
    fun `Entry fee is collected once for every configured teleport priority`() {
        val listener = PlayerTeleportEvent.getHandlerList().registeredListeners
            .first { it.listener is MVPlayerListener }.listener as DynamicListener
        val priorityMapper = requireNotNull(serviceLocator.getActiveService(EventPriorityMapper::class.java))
        val registration = requireNotNull(serviceLocator.getActiveService(DynamicListenerRegistration::class.java))
        val home = player.location

        for (priority in EventPriority.entries) {
            HandlerList.unregisterAll(listener)
            priorityMapper.setPriority("mvcore-player-teleport", priority)
            registration.register(listener, multiverseCore)

            player.inventory.clear()
            player.inventory.setItem(0, ItemStack(Material.DIAMOND, 2))
            assertTrue(player.teleport(location), priority.name)
            assertEquals(0, diamonds(), priority.name)
            assertTrue(player.teleport(home))
        }
    }

    private fun onTeleport(priority: EventPriority, action: (PlayerTeleportEvent) -> Unit) {
        server.pluginManager.registerEvent(PlayerTeleportEvent::class.java, object : Listener {}, priority,
            { _, event -> action(event as PlayerTeleportEvent) }, multiverseCore)
    }

    private fun diamonds(payer: PlayerMock = player): Int =
        payer.inventory.all(Material.DIAMOND).values.sumOf { it.amount }
}
