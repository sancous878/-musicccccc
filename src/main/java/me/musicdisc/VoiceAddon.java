package me.musicdisc;

import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.VolumeCategory;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.opus.OpusEncoderMode;
import org.bukkit.block.Block;

import java.util.UUID;

/** Связь с Simple Voice Chat. */
final class VoiceAddon implements VoicechatPlugin {

    private static final String CATEGORY = "music_discs";
    private static final float DISTANCE = 48f;

    private volatile VoicechatServerApi api;

    @Override
    public String getPluginId() {
        return "musicdisc";
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, event -> {
            api = event.getVoicechat();
            VolumeCategory category = api.volumeCategoryBuilder()
                    .setId(CATEGORY)
                    .setName("Music Discs")
                    .setDescription("Музыка из проигрывателей")
                    .build();
            api.registerVolumeCategory(category);
        });
    }

    /** Возвращает null, если голосовой чат ещё не запущен. */
    AudioPlayer play(Block block, short[] audio) {
        VoicechatServerApi server = api;
        if (server == null) return null;
        LocationalAudioChannel channel = server.createLocationalAudioChannel(
                UUID.randomUUID(),
                server.fromServerLevel(block.getWorld()),
                server.createPosition(block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5));
        if (channel == null) return null;
        channel.setCategory(CATEGORY);
        channel.setDistance(DISTANCE);
        AudioPlayer player = server.createAudioPlayer(channel, server.createEncoder(OpusEncoderMode.AUDIO), audio);
        player.startPlaying();
        return player;
    }
}
