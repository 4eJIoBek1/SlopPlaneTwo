/*
 * Adapted from The MIT License (MIT)
 *
 * Copyright (c) 2020-2026 DaPorkchop_
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy,
 * modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software
 * is furnished to do so, subject to the following conditions:
 *
 * Any persons and/or organizations using this software must include the above copyright notice and this permission notice,
 * provide sufficient credit to the original authors of the project (IE: DaPorkchop_), as well as provide a link to the original project.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS
 * BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package net.daporkchop.fp2.impl.mc.forge1_12_2.asm.core.client.network;

import net.daporkchop.fp2.impl.mc.forge1_12_2.FP2Forge1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.interfaz.client.network.IMixinNetHandlerPlayClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.player.FarPlayerClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.world.FWorldClient1_12;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.play.server.SPacketBlockChange;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.network.play.server.SPacketExplosion;
import net.minecraft.network.play.server.SPacketJoinGame;
import net.minecraft.network.play.server.SPacketMultiBlockChange;
import net.minecraft.network.play.server.SPacketRespawn;
import net.minecraft.network.play.server.SPacketSpawnPosition;
import net.minecraft.network.play.server.SPacketUnloadChunk;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;

import static net.daporkchop.fp2.core.FP2Core.*;
import static net.daporkchop.lib.common.util.PValidation.*;
import static net.daporkchop.lib.common.util.PorkUtil.*;

/**
 * @author DaPorkchop_
 */
@Mixin(NetHandlerPlayClient.class)
public abstract class MixinNetHandlerPlayClient1_12 implements IMixinNetHandlerPlayClient1_12 {
    @Shadow
    private WorldClient world;

    @Unique
    protected FWorldClient1_12 fp2_worldClient;
    @Unique
    protected FarPlayerClient1_12 fp2_playerClient;

    @Override
    public void fp2_initClient() {
        checkState(this.fp2_worldClient == null && this.fp2_playerClient == null, "already initialized!");

        this.fp2_worldClient = new FWorldClient1_12((FP2Forge1_12) fp2(), uncheckedCast(this)).init();
        this.fp2_playerClient = new FarPlayerClient1_12((FP2Forge1_12) fp2(), this.fp2_worldClient, uncheckedCast(this));
    }

    @Override
    public void fp2_closeClient() {
        if (this.fp2_worldClient == null && this.fp2_playerClient == null) {
            fp2().log().alert("attempted to close client world, but it was either not initialized or already closed!");
            return;
        }

        //try-with-resources to ensure everything is closed
        try (FWorldClient1_12 worldClient = this.fp2_worldClient;
             FarPlayerClient1_12 playerClient = this.fp2_playerClient) {
            this.fp2_worldClient = null;
            this.fp2_playerClient = null;
        }
    }

    @Override
    public Optional<FWorldClient1_12> fp2_worldClient() {
        return Optional.ofNullable(this.fp2_worldClient);
    }

    @Override
    public Optional<FarPlayerClient1_12> fp2_playerClient() {
        return Optional.ofNullable(this.fp2_playerClient);
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;<init>*",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_$init$_doInit(CallbackInfo ci) {
        this.fp2_initClient();
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;cleanup()V",
            at = @At("HEAD"),
            require = 1, allow = 1)
    private void fp2_cleanup_doClose(CallbackInfo ci) {
        this.fp2_closeClient();
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleJoinGame(Lnet/minecraft/network/play/server/SPacketJoinGame;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleJoinGame_notifyClientCache(SPacketJoinGame packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            this.fp2_playerClient.clientOnlyManager().onWorldChanged(this.world);
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleRespawn(Lnet/minecraft/network/play/server/SPacketRespawn;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleRespawn_notifyClientCache(SPacketRespawn packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            String worldType = packet.getWorldType() != null ? packet.getWorldType().getName() : "";
            this.fp2_playerClient.clientOnlyManager().onRespawn(this.world, worldType);
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleSpawnPosition(Lnet/minecraft/network/play/server/SPacketSpawnPosition;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleSpawnPosition_notifyClientCache(SPacketSpawnPosition packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            this.fp2_playerClient.clientOnlyManager().onSpawnPosition(packet.getSpawnPos());
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleChunkData(Lnet/minecraft/network/play/server/SPacketChunkData;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleChunkData_notifyClientCache(SPacketChunkData packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            this.fp2_playerClient.clientOnlyManager().onChunkData(packet.getChunkX(), packet.getChunkZ(), packet.isFullChunk());
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;processChunkUnload(Lnet/minecraft/network/play/server/SPacketUnloadChunk;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/WorldClient;doPreChunk(IIZ)V",
                    shift = At.Shift.BEFORE),
            require = 1, allow = 1)
    private void fp2_processChunkUnload_notifyClientCache(SPacketUnloadChunk packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            this.fp2_playerClient.clientOnlyManager().onChunkUnload(packet.getX(), packet.getZ());
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleBlockChange(Lnet/minecraft/network/play/server/SPacketBlockChange;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleBlockChange_notifyClientCache(SPacketBlockChange packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            BlockPos pos = packet.getBlockPosition();
            this.fp2_playerClient.clientOnlyManager().onBlockChanged(pos.getX(), pos.getZ());
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleMultiBlockChange(Lnet/minecraft/network/play/server/SPacketMultiBlockChange;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleMultiBlockChange_notifyClientCache(SPacketMultiBlockChange packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            for (SPacketMultiBlockChange.BlockUpdateData update : packet.getChangedBlocks()) {
                BlockPos pos = update.getPos();
                this.fp2_playerClient.clientOnlyManager().onBlockChanged(pos.getX(), pos.getZ());
            }
        }
    }

    @Inject(method = "Lnet/minecraft/client/network/NetHandlerPlayClient;handleExplosion(Lnet/minecraft/network/play/server/SPacketExplosion;)V",
            at = @At("RETURN"),
            require = 1, allow = 1)
    private void fp2_handleExplosion_notifyClientCache(SPacketExplosion packet, CallbackInfo ci) {
        if (this.fp2_playerClient != null) {
            for (BlockPos pos : packet.getAffectedBlockPositions()) {
                this.fp2_playerClient.clientOnlyManager().onBlockChanged(pos.getX(), pos.getZ());
            }
        }
    }
}
