/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.debug.level;

import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.testframework.DynamicTest;
import net.neoforged.testframework.annotation.ForEachTest;
import net.neoforged.testframework.annotation.TestHolder;
import net.neoforged.testframework.gametest.EmptyTemplate;
import net.neoforged.testframework.gametest.ExtendedGameTestHelper;

@ForEachTest(groups = LevelTests.GROUP)
public class LevelTests {
    public static final String GROUP = "level";

    @GameTest
    @EmptyTemplate
    @TestHolder(description = "Local chunk batches respect the client quota and prioritize nearby chunks")
    static void localChunkBatchQuota(ExtendedGameTestHelper helper) {
        var level = helper.getLevel();
        var map = level.getChunkSource().chunkMap;
        var origin = helper.absolutePos(BlockPos.ZERO);
        var center = new ChunkPos(origin);
        var positions = ChunkPos.rangeClosed(center, 1).toList();
        helper.startSequence()
                .thenWaitUntil(() -> helper.assertTrue(positions.stream().allMatch(pos -> map.getChunkToSend(pos.toLong()) != null), "Waiting for ticking chunks"))
                .thenExecute(() -> {
                    var player = new FakePlayer(level, new GameProfile(UUID.randomUUID(), "ChunkTest"));
                    player.setPos(origin.getCenter());
                    var sender = new PlayerChunkSender(true);
                    sender.markChunkPendingToSend(level.getChunkAt(origin));
                    sender.sendNextChunks(player);
                    sender.onChunkBatchReceivedByClient(8);
                    positions.forEach(pos -> sender.markChunkPendingToSend(level.getChunk(pos.x, pos.z)));
                    sender.sendNextChunks(player);
                    var pending = positions.stream().filter(pos -> sender.isPending(pos.toLong())).toList();
                    helper.assertTrue(pending.size() == 1, "Expected one pending chunk after sending eight");
                    helper.assertTrue(center.distanceSquared(pending.getFirst()) == 2, "Expected a corner chunk to be sent last");
                    sender.sendNextChunks(player);
                    helper.assertFalse(sender.isPending(pending.getFirst().toLong()), "The next batch should send the remaining chunk");
                    sender.onChunkBatchReceivedByClient(2);
                    sender.onChunkBatchReceivedByClient(2);
                    sender.onChunkBatchReceivedByClient(16); // No batch left to acknowledge.
                    positions.forEach(pos -> sender.markChunkPendingToSend(level.getChunk(pos.x, pos.z)));
                    sender.sendNextChunks(player);
                    helper.assertTrue(positions.stream().filter(pos -> sender.isPending(pos.toLong())).count() == 7, "Expected the slow client's quota of two");
                })
                .thenSucceed();
    }

    /**
     * Simple test to ensure custom game rules can be registered correctly and used in game.
     * <p>
     * To test these game rules use the following commands.
     * <br>If the game rules are registered correctly, they should show up as auto-completion values and be able to be changed to valid values based on their types.
     * <br>These game rules should also show up and be editable under the {@code Edit Game Rules} screen, when creating a new world.
     * <br>{@code Create new world > More (tab) > Game Rules > Misc}
     * <ul>
     * <li>
     *
     * <pre>{@code /gamerule neotests_custom_game_rule:custom_boolean_game_rule <true|false>}</pre>
     *
     * </li>
     * Should be able to be set to either {@code true} or {@code false} (Defaulting to {@code true}).
     *
     * <li>
     *
     * <pre>{@code /gamerule neotests_custom_game_rule:custom_integer_game_rule <some integer>}</pre>
     *
     * </li>
     * Should be able to be set to any integer value (Defaulting to {@code 1337}).
     * </ul>
     */
    @GameTest
    @EmptyTemplate
    @TestHolder(description = "Tests if custom game rules work")
    static void customGameRule(final DynamicTest test) {
        final GameRules.Key<GameRules.BooleanValue> booleanGameRule = GameRules.register("%s:custom_boolean_game_rule".formatted(test.createModId()), GameRules.Category.MISC, GameRules.BooleanValue.create(true));
        final GameRules.Key<GameRules.IntegerValue> integerGameRule = GameRules.register("%s:custom_integer_game_rule".formatted(test.createModId()), GameRules.Category.MISC, GameRules.IntegerValue.create(1337));

        test.eventListeners().forge().addListener((EntityTickEvent.Pre event) -> {
            if (event.getEntity() instanceof ServerPlayer player && player.getGameProfile().getName().equals("test-mock-player")) {
                if (player.level().getGameRules().getBoolean(booleanGameRule)) {
                    player.setHealth(player.getHealth() - player.level().getGameRules().getInt(integerGameRule));
                }
            }
        });

        test.onGameTest(helper -> {
            final ServerPlayer player = helper.makeTickingMockServerPlayerInCorner(GameType.SURVIVAL);

            final var boolRule = player.level().getGameRules().getRule(booleanGameRule);
            final var intRule = player.level().getGameRules().getRule(integerGameRule);

            final var oldBool = boolRule.get();
            final var oldInt = intRule.get();

            helper.startSequence()
                    .thenExecute(() -> boolRule.set(true, player.server))
                    .thenExecute(() -> intRule.set(12, player.server))

                    .thenIdle(1)
                    .thenExecute(() -> helper.assertEntityProperty(player, ServerPlayer::getHealth, "player health", 8f))

                    .thenExecute(() -> boolRule.set(oldBool, player.server))
                    .thenExecute(() -> intRule.set(oldInt, player.server))
                    .thenSucceed();
        });
    }
}
