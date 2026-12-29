/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.mixins;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.material.FluidState;
import net.neoforged.neoforge.client.textures.FluidSpriteCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.neoforge.render.FluidRendererImpl$DefaultRenderContext", remap = false)
abstract class SodiumFluidSpritesMixin {
    // Sodium owns a separate mutable render context per worker. Never share a public API result.
    @Unique
    private final TextureAtlasSprite[] karma$fluidSprites = new TextureAtlasSprite[3];

    @Redirect(method = "render()V", at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/client/textures/FluidSpriteCache;getFluidSprites(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/material/FluidState;)[Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;"), require = 0)
    private TextureAtlasSprite[] karma$resolveFluidSprites(BlockAndTintGetter level, BlockPos pos, FluidState fluid) {
        FluidSpriteCache.fillFluidSprites(level, pos, fluid, this.karma$fluidSprites);
        return this.karma$fluidSprites;
    }
}
