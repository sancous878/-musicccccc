package me.musicdisc;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;

/** Скачивает mp3/wav и переводит в формат голосового чата: 48 кГц, 16 бит, моно. */
final class AudioLoader {

    private static final int RATE = 48000;
    private static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final int MAX_SECONDS = 600;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    short[] load(String url) throws Exception {
        byte[] data = download(URI.create(url));
        boolean wav = data.length > 4 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F';
        short[] audio = wav ? decodeWav(data) : decodeMp3(data);
        if (audio.length == 0) {
            throw new IOException("это не mp3/wav. Нужна прямая ссылка на файл");
        }
        return audio;
    }

    /** Не даём игрокам заставить сервер ходить по внутренней сети. */
    static void checkAddress(URI uri) throws IOException {
        String scheme = uri.getScheme();
        if (uri.getHost() == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IOException("ссылка должна начинаться с http:// или https://");
        }
        for (InetAddress a : InetAddress.getAllByName(uri.getHost())) {
            boolean uniqueLocalV6 = a.getAddress().length == 16 && (a.getAddress()[0] & 0xFE) == 0xFC;
            if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                    || a.isSiteLocalAddress() || a.isMulticastAddress() || uniqueLocalV6) {
                throw new IOException("этот адрес запрещён");
            }
        }
    }

    private byte[] download(URI uri) throws Exception {
        for (int redirects = 0; redirects <= 5; redirects++) {
            checkAddress(uri);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "MusicDisc/1.0")
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                int code = response.statusCode();
                if (code >= 300 && code < 400) {
                    String next = response.headers().firstValue("location")
                            .orElseThrow(() -> new IOException("пустое перенаправление"));
                    uri = uri.resolve(next);
                    continue;
                }
                if (code != 200) {
                    throw new IOException("сайт ответил кодом " + code);
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                long deadline = System.currentTimeMillis() + 60_000;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    if (out.size() > MAX_BYTES) throw new IOException("файл больше 20 МБ");
                    if (System.currentTimeMillis() > deadline) throw new IOException("слишком долгая загрузка");
                }
                return out.toByteArray();
            }
        }
        throw new IOException("слишком много перенаправлений");
    }

    private short[] decodeMp3(byte[] data) throws Exception {
        Bitstream stream = new Bitstream(new ByteArrayInputStream(data));
        Decoder decoder = new Decoder();
        Pcm pcm = new Pcm();
        int rate = 0;
        try {
            Header header;
            while ((header = stream.readFrame()) != null) {
                SampleBuffer frame = (SampleBuffer) decoder.decodeFrame(header, stream);
                rate = frame.getSampleFrequency();
                pcm.addMono(frame.getBuffer(), frame.getBufferLength(), frame.getChannelCount());
                stream.closeFrame();
                pcm.checkLength(rate);
            }
        } finally {
            stream.close();
        }
        return rate == 0 ? new short[0] : resample(pcm.toArray(), rate);
    }

    private short[] decodeWav(byte[] data) throws Exception {
        try (AudioInputStream source = AudioSystem.getAudioInputStream(new ByteArrayInputStream(data))) {
            AudioFormat in = source.getFormat();
            AudioFormat target = new AudioFormat(in.getSampleRate(), 16, in.getChannels(), true, false);
            try (AudioInputStream converted = AudioSystem.getAudioInputStream(target, source)) {
                byte[] bytes = converted.readAllBytes();
                short[] samples = new short[bytes.length / 2];
                for (int i = 0; i < samples.length; i++) {
                    samples[i] = (short) ((bytes[i * 2] & 0xFF) | (bytes[i * 2 + 1] << 8));
                }
                Pcm pcm = new Pcm();
                pcm.addMono(samples, samples.length, in.getChannels());
                int rate = (int) in.getSampleRate();
                pcm.checkLength(rate);
                return resample(pcm.toArray(), rate);
            }
        }
    }

    private static short[] resample(short[] input, int rate) {
        if (rate == RATE || input.length == 0) return input;
        short[] out = new short[(int) ((long) input.length * RATE / rate)];
        for (int i = 0; i < out.length; i++) {
            double pos = (double) i * rate / RATE;
            int left = (int) pos;
            int right = Math.min(left + 1, input.length - 1);
            out[i] = (short) (input[left] + (input[right] - input[left]) * (pos - left));
        }
        return out;
    }

    private static final class Pcm {
        private short[] data = new short[RATE];
        private int size;

        void addMono(short[] samples, int length, int channels) {
            for (int i = 0; i + channels <= length; i += channels) {
                int sum = 0;
                for (int c = 0; c < channels; c++) sum += samples[i + c];
                if (size == data.length) data = Arrays.copyOf(data, size * 2);
                data[size++] = (short) (sum / channels);
            }
        }

        void checkLength(int rate) throws IOException {
            if (size > (long) rate * MAX_SECONDS) throw new IOException("трек длиннее 10 минут");
        }

        short[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }
}
