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

package net.daporkchop.fp2.impl.mc.forge1_12_2.client.player;

import lombok.Getter;
import lombok.NonNull;
import net.daporkchop.fp2.core.client.player.AbstractFarPlayerClient;
import net.daporkchop.fp2.core.config.FP2Config;
import net.daporkchop.fp2.core.engine.api.ctx.IFarClientContext;
import net.daporkchop.fp2.core.engine.server.tracking.Tracker;
import net.daporkchop.fp2.core.network.IPacket;
import net.daporkchop.fp2.core.network.packet.debug.client.CPacketDebugDropAllTiles;
import net.daporkchop.fp2.core.network.packet.standard.client.CPacketClientConfig;
import net.daporkchop.fp2.core.util.annotation.CalledFromAnyThread;
import net.daporkchop.fp2.impl.mc.forge1_12_2.FP2Forge1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.asm.at.client.network.ATNetHandlerPlayClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.cache.ClientOnlyCacheManager1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.world.FWorldClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.client.world.level.FLevelClient1_12;
import net.daporkchop.fp2.impl.mc.forge1_12_2.network.FP2Network1_12_2;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;

/**
 * @author DaPorkchop_
 */
@Getter
public class FarPlayerClient1_12 extends AbstractFarPlayerClient<FP2Forge1_12> {
    @NonNull
    protected final FP2Forge1_12 fp2;
    @NonNull
    protected final FWorldClient1_12 world;
    @NonNull
    protected final NetHandlerPlayClient netHandlerPlayClient;
    @NonNull
    protected final ClientOnlyCacheManager1_12 clientOnlyManager;

    public FarPlayerClient1_12(@NonNull FP2Forge1_12 fp2, @NonNull FWorldClient1_12 world, @NonNull NetHandlerPlayClient netHandlerPlayClient) {
        this.fp2 = fp2;
        this.world = world;
        this.netHandlerPlayClient = netHandlerPlayClient;
        this.clientOnlyManager = new ClientOnlyCacheManager1_12(fp2, world, netHandlerPlayClient);
    }

    @Override
    protected FLevelClient1_12 loadActiveLevel() {
        WorldClient worldClient = ((ATNetHandlerPlayClient1_12) this.netHandlerPlayClient).getWorld();
        return this.world.loadLevel(FP2Forge1_12.getIdentifierForWorld(worldClient), worldClient);
    }

    @Override
    protected void onHandshakeReceived() {
        this.clientOnlyManager.onServerHandshakeReceived();
    }

    @Override
    public void ready() {
        this.clientOnlyManager.onClientReady();
        super.ready();
    }

    @CalledFromAnyThread
    @Override
    public void send(@NonNull IPacket packet) {
        if (this.handshakeReceived) {
            FP2Network1_12_2.sendToServer(packet);
        } else if (packet instanceof CPacketClientConfig) {
            this.clientOnlyManager.onConfigPacket(((CPacketClientConfig) packet).config);
        } else if (packet instanceof CPacketDebugDropAllTiles) {
            this.clientOnlyManager.dropAllTiles();
        }
    }

    @CalledFromAnyThread
    @Override
    public IFarClientContext activeContext() {
        IFarClientContext ctx = super.activeContext();
        return ctx != null ? ctx : this.clientOnlyManager.activeContext();
    }

    @CalledFromAnyThread
    @Override
    public FP2Config config() {
        FP2Config cfg = super.config();
        return cfg != null ? cfg : this.clientOnlyManager.activeConfig();
    }

    @CalledFromAnyThread
    @Override
    public Tracker.Stats debugTrackerStats() {
        Tracker.Stats stats = super.debugTrackerStats();
        return stats != null ? stats : this.clientOnlyManager.debugTrackerStats();
    }

    @CalledFromAnyThread
    @Override
    public void close() {
        try (ClientOnlyCacheManager1_12 manager = this.clientOnlyManager) {
            super.close();
        }
    }
}
