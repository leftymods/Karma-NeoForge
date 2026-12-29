package net.neoforged.neoforge.network.payload;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.internal.versions.neoforge.NeoForgeVersion;

/**
 * C2S payload for Karma mod admin actions. Server enforces OP permission level 4 on all mutations.
 */
public record KarmaModActionPayload(
        int action,
        String arg1,
        String arg2
) implements CustomPacketPayload {
    public static final int ACTION_OPEN_PANEL = 0;
    public static final int ACTION_INSTALL_MODRINTH = 1;
    public static final int ACTION_UPDATE_MOD = 2;
    public static final int ACTION_TOGGLE_MOD = 3;
    public static final int ACTION_REMOVE_MOD = 4;
    public static final int ACTION_REFRESH = 5;
    public static final int ACTION_TOGGLE_SERVER_FERRITE = 6;

    public static final Type<KarmaModActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(NeoForgeVersion.MOD_ID, "karma_mod_action"));

    public static final StreamCodec<FriendlyByteBuf, KarmaModActionPayload> STREAM_CODEC = StreamCodec.ofMember(
            KarmaModActionPayload::write, KarmaModActionPayload::read);

    public static KarmaModActionPayload read(FriendlyByteBuf buf) {
        return new KarmaModActionPayload(buf.readVarInt(), buf.readUtf(256), buf.readUtf(256));
    }

    public void write(FriendlyByteBuf buf) {
        buf.writeVarInt(action);
        buf.writeUtf(arg1 == null ? "" : arg1, 256);
        buf.writeUtf(arg2 == null ? "" : arg2, 256);
    }

    @Override
    public Type<KarmaModActionPayload> type() {
        return TYPE;
    }
}
