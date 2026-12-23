#include "tela_audio.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define CHECK(cond, msg) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL [%s:%d]: %s (cond: %s)\n", __FILE__, __LINE__, msg, #cond); \
        exit(1); \
    } \
} while (0)

#define CHECK_OK(call) do { \
    int _rc = (call); \
    if (_rc != TA_OK) { \
        fprintf(stderr, "FAIL [%s:%d]: %s returned %d (%s)\n", __FILE__, __LINE__, #call, _rc, ta_error_string(_rc)); \
        exit(1); \
    } \
} while (0)

static void gen_sine(int16_t* pcm, int samples, double hz, int rate, double amp) {
    for (int i = 0; i < samples; i++) {
        pcm[i] = (int16_t)(sin(2.0 * M_PI * hz * (double)i / (double)rate) * amp * 32767.0);
    }
}

static double rms_norm(const int16_t* pcm, int n) {
    if (n <= 0) return 0.0;
    double s = 0.0;
    for (int i = 0; i < n; i++) {
        double v = (double)pcm[i] / 32768.0;
        s += v * v;
    }
    return sqrt(s / (double)n);
}

static int zero_crossings(const int16_t* pcm, int n) {
    int z = 0, prev = 0;
    for (int i = 0; i < n; i++) {
        int v = pcm[i];
        if (v != 0) {
            if (prev != 0 && ((v > 0) != (prev > 0))) z++;
            prev = v;
        }
    }
    return z;
}

static void test_opus(void) {
    int rates[] = {16000, 24000, 48000};
    int ms_list[] = {20, 60};
    for (int r = 0; r < 3; r++) {
        for (int m = 0; m < 2; m++) {
            int rate = rates[r], ms = ms_list[m];
            int frame = rate * ms / 1000;
            TelaHandle enc = NULL, dec = NULL;
            CHECK_OK(ta_create(TA_CODEC_OPUS, TA_DIR_ENCODE, &enc));
            CHECK_OK(ta_create(TA_CODEC_OPUS, TA_DIR_DECODE, &dec));
            CHECK_OK(ta_set_int(enc, TA_PARAM_SAMPLE_RATE, rate));
            CHECK_OK(ta_set_int(enc, TA_PARAM_CHANNELS, 1));
            CHECK_OK(ta_set_int(enc, TA_PARAM_FRAME_DURATION_MS, ms));
            CHECK_OK(ta_set_int(enc, TA_PARAM_BITRATE, 32000));
            CHECK_OK(ta_set_int(dec, TA_PARAM_SAMPLE_RATE, rate));
            CHECK_OK(ta_set_int(dec, TA_PARAM_CHANNELS, 1));
            CHECK_OK(ta_open(enc));
            CHECK_OK(ta_open(dec));

            int got_bytes = 0, got_frame = 0;
            CHECK_OK(ta_get_int(enc, TA_PARAM_FRAME_BYTES, &got_bytes));
            CHECK(got_bytes == frame * 2, "opus frame_bytes mismatch");
            CHECK_OK(ta_get_int(enc, TA_PARAM_FRAME_SIZE_SAMPLES, &got_frame));
            CHECK(got_frame == frame, "opus frame_size mismatch");

            uint8_t packet[4000];
            int16_t* pcm = (int16_t*)calloc((size_t)frame, sizeof(int16_t));
            int16_t* out = (int16_t*)calloc((size_t)frame * 3, sizeof(int16_t));
            gen_sine(pcm, frame, 440.0, rate, 0.6);

            int total_out_samples = 0;
            double sum_rms = 0;
            int packets = 20;
            for (int i = 0; i < packets; i++) {
                int nb = 0;
                CHECK_OK(ta_encode_packet(enc, pcm, frame, packet, sizeof(packet), &nb));
                CHECK(nb > 0 && nb <= 4000, "invalid opus encoded size");
                int ns = 0;
                CHECK_OK(ta_decode_packet(dec, packet, nb, out, frame * 2, &ns));
                CHECK(ns == frame, "opus decode returned wrong sample count");
                sum_rms += rms_norm(out, ns);
                total_out_samples += ns;
            }
            CHECK(total_out_samples == frame * packets, "total decoded samples mismatch");
            CHECK(sum_rms / packets > 0.2, "opus roundtrip sine lost energy");

            /* PLC: with NULL packet opus_decode fills requested capacity with PLC samples */
            int plc_samples = 0;
            CHECK_OK(ta_decode_packet(dec, NULL, 0, out, frame, &plc_samples));
            CHECK(plc_samples == frame, "opus PLC fills requested frame capacity");

            /* Invalid frame size returns error code, not crash */
            uint8_t dummy[100];
            int bad_out = 0;
            int bad_rc = ta_encode_packet(enc, pcm, frame + 3, dummy, sizeof(dummy), &bad_out);
            CHECK(bad_rc != TA_OK, "invalid opus frame size must fail cleanly");
            free(pcm);
            free(out);
            CHECK_OK(ta_destroy(enc));
            CHECK_OK(ta_destroy(dec));
        }
    }
    printf("  [OK] Opus encode/decode/PLC across 16k/24k/48k 20ms/60ms\n");
}

static void test_speex(void) {
    int rates[] = {8000, 16000, 32000};
    for (int r = 0; r < 3; r++) {
        int rate = rates[r];
        TelaHandle enc = NULL, dec = NULL;
        CHECK_OK(ta_create(TA_CODEC_SPEEX, TA_DIR_ENCODE, &enc));
        CHECK_OK(ta_create(TA_CODEC_SPEEX, TA_DIR_DECODE, &dec));
        ta_set_int(enc, TA_PARAM_SAMPLE_RATE, rate);
        ta_set_int(dec, TA_PARAM_SAMPLE_RATE, rate);
        ta_set_int(enc, TA_PARAM_QUALITY, 6);
        ta_set_int(enc, TA_PARAM_DENOISE, 1);
        CHECK_OK(ta_open(enc));
        CHECK_OK(ta_open(dec));

        int frame = 0;
        CHECK_OK(ta_get_int(enc, TA_PARAM_FRAME_SIZE_SAMPLES, &frame));
        CHECK(frame > 0, "speex frame size");

        int16_t* pcm = (int16_t*)malloc((size_t)frame * sizeof(int16_t));
        int16_t* out = (int16_t*)calloc((size_t)frame * 2, sizeof(int16_t));
        gen_sine(pcm, frame, 400.0, rate, 0.5);
        uint8_t packet[512];

        int total = 0;
        double energy = 0;
        for (int i = 0; i < 20; i++) {
            int nb = 0;
            CHECK_OK(ta_encode_packet(enc, pcm, frame, packet, sizeof(packet), &nb));
            CHECK(nb > 0, "speex packet bytes");
            int ns = 0;
            CHECK_OK(ta_decode_packet(dec, packet, nb, out, frame * 2, &ns));
            CHECK(ns == frame, "speex decoded samples");
            energy += rms_norm(out, ns);
            total += ns;
        }
        CHECK(energy / 20.0 > 0.05, "speex decoded energy too low");

        /* Length header mode */
        ta_set_int(enc, TA_PARAM_ADD_LENGTH_HEADER, 1);
        ta_set_int(dec, TA_PARAM_STRIP_LENGTH_HEADER, -1);
        int nb = 0;
        CHECK_OK(ta_encode_packet(enc, pcm, frame, packet, sizeof(packet), &nb));
        CHECK(packet[0] == (uint8_t)(nb - 1), "1-byte length prefix value");
        int ns = 0;
        CHECK_OK(ta_decode_packet(dec, packet, nb, out, frame * 2, &ns));
        CHECK(ns == frame, "speex length-header decode");

        /* Header probe via get_data */
        int hdr_size = 0;
        CHECK_OK(ta_get_data(enc, TA_PARAM_HEADER_DATA, NULL, &hdr_size));
        CHECK(hdr_size > 0, "speex header size probe");
        uint8_t* hdr = (uint8_t*)malloc((size_t)hdr_size);
        CHECK_OK(ta_get_data(enc, TA_PARAM_HEADER_DATA, hdr, &hdr_size));
        CHECK(memcmp(hdr, "Speex   ", 8) == 0, "Speex header magic");
        free(hdr);

        free(pcm);
        free(out);
        ta_destroy(enc);
        ta_destroy(dec);
    }
    printf("  [OK] Speex NB/WB/UWB roundtrip, denoise, length-prefix, Speex header\n");
}

static void test_mp3(void) {
    if (ta_has_codec(TA_CODEC_MP3, TA_DIR_ENCODE)) {
        TelaHandle enc = NULL;
        CHECK_OK(ta_create(TA_CODEC_MP3, TA_DIR_ENCODE, &enc));
        CHECK_OK(ta_set_int(enc, TA_PARAM_SAMPLE_RATE, 16000));
        CHECK_OK(ta_set_int(enc, TA_PARAM_CHANNELS, 1));
        CHECK_OK(ta_set_int(enc, TA_PARAM_BITRATE, 48000));
        CHECK_OK(ta_open(enc));

        int seconds_samples = 16000; /* 1 second */
        int16_t* pcm = (int16_t*)malloc((size_t)seconds_samples * sizeof(int16_t));
        gen_sine(pcm, seconds_samples, 440.0, 16000, 0.5);

        size_t cap = (size_t)seconds_samples * 2 + 65536;
        uint8_t* mp3 = (uint8_t*)malloc(cap);
        size_t used = 0;

        /* Feed in awkward chunk sizes to test stream encoder buffering */
        int offsets[] = {37, 513, 100, 1600, 37, 2222, 64};
        int pos = 0, step = 0;
        while (pos < seconds_samples) {
            int chunk = offsets[step % 7];
            step++;
            if (pos + chunk > seconds_samples) chunk = seconds_samples - pos;
            int bound = ta_encode_bound(enc, chunk);
            CHECK(bound > 0, "mp3 encode bound");
            uint8_t* tmp = (uint8_t*)malloc((size_t)bound);
            int nb = 0;
            CHECK_OK(ta_encode_stream(enc, pcm + pos, chunk, tmp, bound, &nb));
            memcpy(mp3 + used, tmp, (size_t)nb);
            used += (size_t)nb;
            free(tmp);
            pos += chunk;
        }
        uint8_t* tail = (uint8_t*)malloc(16384);
        int tail_nb = 0;
        CHECK_OK(ta_flush_encoder(enc, tail, 16384, &tail_nb));
        memcpy(mp3 + used, tail, (size_t)tail_nb);
        used += (size_t)tail_nb;
        free(tail);
        CHECK(used > 2000, "MP3 produced bytes");

        /* Decode MP3 with tiny arbitrary byte feeds (simulates network WS chunks) */
        TelaHandle dec = NULL;
        CHECK_OK(ta_create(TA_CODEC_MP3, TA_DIR_DECODE, &dec));
        CHECK_OK(ta_open(dec));

        int16_t* decoded = (int16_t*)calloc(seconds_samples * 3, sizeof(int16_t));
        int decoded_total = 0;
        size_t in_pos = 0;
        int16_t tmp_pcm[4096];
        while (in_pos < used) {
            int feed = (int)((in_pos * 7) % 61) + 1;
            if (in_pos + (size_t)feed > used) feed = (int)(used - in_pos);
            int ns = 0;
            CHECK_OK(ta_decode_stream(dec, mp3 + in_pos, feed, tmp_pcm, 4096, &ns));
            CHECK(decoded_total + ns < seconds_samples * 3, "decoded buffer bound (feed)");
            memcpy(decoded + decoded_total, tmp_pcm, (size_t)ns * sizeof(int16_t));
            decoded_total += ns;
            in_pos += (size_t)feed;
        }
        /* Drain remaining PCM via ta_read_pcm */
        for (;;) {
            int ns = 0;
            CHECK_OK(ta_read_pcm(dec, tmp_pcm, 4096, &ns));
            if (ns == 0) break;
            CHECK(decoded_total + ns < seconds_samples * 3, "decoded buffer bound");
            memcpy(decoded + decoded_total, tmp_pcm, (size_t)ns * sizeof(int16_t));
            decoded_total += ns;
        }

        int sr = 0, ch = 0;
        CHECK_OK(ta_get_int(dec, TA_PARAM_SAMPLE_RATE, &sr));
        CHECK_OK(ta_get_int(dec, TA_PARAM_CHANNELS, &ch));
                CHECK(sr == 16000, "MP3 decoder detected sample rate 16000");
        CHECK(ch == 1, "MP3 decoder detected mono");
        CHECK(abs(decoded_total - seconds_samples) < 2000, "MP3 decoded duration close to input");
        CHECK(rms_norm(decoded, decoded_total) > 0.2, "MP3 decoded audio energy");
        /* DFT 主峰应接近 440Hz（防止单声道步长用错导致变调回归） */
        int from_s = decoded_total / 4, to_s = (3 * decoded_total) / 4;
        double best_f = 0.0, best_p = -1.0;
        for (double f = 380.0; f <= 500.0; f += 0.5) {
            double omega = 2.0 * 3.14159265358979323846 * f / 16000.0;
            double re = 0.0, im = 0.0;
            for (int i = from_s; i < to_s; i++) {
                double w = 0.5 - 0.5 * cos(2.0 * 3.14159265358979323846 * (double)(i - from_s) / (double)(to_s - from_s));
                double v = (double)decoded[i] * w;
                double ang = omega * (double)i;
                re += v * cos(ang);
                im -= v * sin(ang);
            }
            double pw = re * re + im * im;
            if (pw > best_p) { best_p = pw; best_f = f; }
        }
        CHECK(fabs(best_f - 440.0) < 3.0, "MP3 decoded spectral peak should stay near 440Hz");

        /* Cross-check resampling 24kHz -> 16kHz PCM of decoded stream */
        free(pcm);
        free(mp3);
        free(decoded);
        ta_destroy(enc);
        ta_destroy(dec);
        printf("  [OK] MP3 LAME encode (arbitrary chunks) + minimp3 stream decode + auto rate/ch\n");
    } else {
        printf("  [SKIP] MP3 encode (compiled without LAME); minimp3 decoder still available\n");
    }
}

static void test_resampler(void) {
    CHECK(ta_has_resample_backend(TA_RESAMPLE_SOXR) == 1, "libsoxr backend compiled");
    int backends[] = {TA_RESAMPLE_SOXR, TA_RESAMPLE_AUTO, TA_RESAMPLE_SPEEXDSP};
    for (int b = 0; b < 3; b++) {
        if (!ta_has_resample_backend(backends[b])) continue;
        TelaHandle rs = NULL;
        CHECK_OK(ta_resampler_create(24000, 16000, 1, backends[b], -1, &rs));
        int n = 24000 * 2; /* 2s @ 24k */
        int16_t* src = (int16_t*)malloc((size_t)n * sizeof(int16_t));
        gen_sine(src, n, 1000.0, 24000, 0.5);

        int16_t* dst = (int16_t*)calloc(n + 8192, sizeof(int16_t));
        int total = 0, pos = 0;
        int16_t tmp[16384];
        int steps[] = {317, 1024, 96, 2033};
        int s = 0;
        while (pos < n) {
            int chunk = steps[s++ % 4];
            if (pos + chunk > n) chunk = n - pos;
            int out_n = 0;
            CHECK_OK(ta_resampler_process(rs, src + pos, chunk, tmp, 16384, &out_n));
            memcpy(dst + total, tmp, (size_t)out_n * sizeof(int16_t));
            total += out_n;
            pos += chunk;
        }
        for (int iter = 0; iter < 1000; iter++) {
            int out_n = 0;
            CHECK_OK(ta_resampler_flush(rs, tmp, 16384, &out_n));
            memcpy(dst + total, tmp, (size_t)out_n * sizeof(int16_t));
            total += out_n;
            if (out_n == 0) break;
        }
        /* Expected ~32000 samples; allow soxr filter delay tolerance */
        CHECK(total > 31000 && total < 33000, "resampler produced ~32000 samples");
        /* Measure zero crossings after warmup to avoid filter startup transient */
        int zc = zero_crossings(dst + 2000, total - 4000);
        double freq = (double)zc / 2.0 / ((double)(total - 4000) / 16000.0);
        CHECK(freq > 990.0 && freq < 1010.0, "resampled sine frequency ~1000Hz");

        CHECK_OK(ta_resampler_reset(rs));
        CHECK_OK(ta_resampler_destroy(rs));
        free(src);
        free(dst);
    }
    printf("  [OK] Resampler (soxr + auto + speexdsp) 24k->16k streaming chunks + flush, freq accurate\n");
}

static void test_preprocess_and_wav(void) {
    TelaHandle pp = NULL;
    CHECK_OK(ta_create(TA_CODEC_PREPROCESS, TA_DIR_ENCODE, &pp));
    ta_set_int(pp, TA_PARAM_SAMPLE_RATE, 16000);
    ta_set_int(pp, TA_PARAM_DENOISE, 1);
    CHECK_OK(ta_open(pp));
    int16_t in[320], out[320];
    gen_sine(in, 320, 500.0, 16000, 0.3);
    int out_n = 0;
    CHECK_OK(ta_process_pcm(pp, in, 320, out, 320, &out_n));
    CHECK(out_n == 320, "preprocess processed full frame");
    CHECK_OK(ta_process_pcm(pp, in, 100, out, 320, &out_n));
    CHECK(out_n == 0, "partial frame buffered inside preprocess");
    CHECK_OK(ta_process_pcm(pp, in, 220, out, 320, &out_n));
    CHECK(out_n == 320, "preprocess emits buffered frame");
    ta_destroy(pp);

    uint8_t hdr[44];
    CHECK_OK(ta_wav_header(16000, 1, 6400, hdr, 44));
    CHECK(memcmp(hdr, "RIFF", 4) == 0 && memcmp(hdr + 8, "WAVE", 4) == 0, "WAV RIFF header");

    CHECK(ta_destroy(NULL) == TA_OK, "destroy(NULL) is safe");
    CHECK(ta_set_int(NULL, TA_PARAM_SAMPLE_RATE, 16000) == TA_ERR_INVALID_HANDLE, "NULL handle rejected");
    CHECK(ta_resampler_process(NULL, in, 320, out, 320, &out_n) == TA_ERR_INVALID_HANDLE, "NULL resampler rejected");
    printf("  [OK] SpeexDSP preprocess streaming + WAV header + handle safety\n");
}

int main(void) {
    printf("tela_audio version=%s abi=0x%x\n", ta_version(), ta_abi_version());
    test_opus();
    test_speex();
    test_mp3();
    test_resampler();
    test_preprocess_and_wav();
    printf("ALL NATIVE C TESTS PASSED\n");
    return 0;
}
