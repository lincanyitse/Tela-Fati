#include "../ta_internal.h"

#include <stdlib.h>
#include <string.h>

#ifdef TA_WITH_LAME
#include <lame.h>
#endif

#define MINIMP3_IMPLEMENTATION
#define MINIMP3_ONLY_MP3
#define MINIMP3_NO_STDIO
#ifdef _MSC_VER
#pragma warning(push, 0)
#endif
#include "../../third_party/minimp3.h"
#ifdef _MSC_VER
#pragma warning(pop)
#endif

/* ============================ MP3 Encoder (LAME) ============================ */

#ifdef TA_WITH_LAME
typedef struct {
    lame_global_flags* gfp;
    int flushed;
} Mp3EncPriv;

static void lame_silent(const char* fmt, va_list ap) {
    (void)fmt;
    (void)ap;
}

static int mp3_enc_open(TaContext* ctx) {
    Mp3EncPriv* p = (Mp3EncPriv*)ctx->private_data;
    p->gfp = lame_init();
    if (!p->gfp) return ta_fail(ctx, TA_ERR_INIT_FAILED, "lame_init failed");

    lame_set_errorf(p->gfp, lame_silent);
    lame_set_debugf(p->gfp, lame_silent);
    lame_set_msgf(p->gfp, lame_silent);

    int out_rate = ctx->out_sample_rate > 0 ? ctx->out_sample_rate : ctx->sample_rate;
    lame_set_in_samplerate(p->gfp, ctx->sample_rate);
    lame_set_out_samplerate(p->gfp, out_rate);
    lame_set_num_channels(p->gfp, ctx->channels);
    lame_set_mode(p->gfp, ctx->channels == 1 ? MONO : JOINT_STEREO);
    lame_set_bWriteVbrTag(p->gfp, 0);
    lame_set_write_id3tag_automatic(p->gfp, 0);
    lame_set_quality(p->gfp, 2);

    if (ctx->vbr == 1) {
        int q = ctx->vbr_quality >= 0 ? ctx->vbr_quality : 4;
        if (q < 0) q = 0;
        if (q > 9) q = 9;
        lame_set_VBR(p->gfp, vbr_default);
        lame_set_VBR_q(p->gfp, q);
    } else {
        lame_set_VBR(p->gfp, vbr_off);
        int br = ctx->bitrate > 0 ? ctx->bitrate / 1000 : 128;
        if (br < 8) br = 8;
        if (br > 320) br = 320;
        lame_set_brate(p->gfp, br);
    }

    if (lame_init_params(p->gfp) < 0) {
        lame_close(p->gfp);
        p->gfp = NULL;
        return ta_fail(ctx, TA_ERR_INIT_FAILED, "lame_init_params failed for rate=%d out=%d ch=%d", ctx->sample_rate, out_rate, ctx->channels);
    }

    int version = lame_get_version(p->gfp); /* 1=MPEG1, 0=MPEG2, 2=MPEG2.5 */
    ctx->frame_size_samples = (version == 1) ? 1152 : 576;
    ctx->frame_duration_ms = (ctx->frame_size_samples * 1000) / out_rate;
    ctx->out_sample_rate = out_rate;
    ctx->bitrate = lame_get_brate(p->gfp) * 1000;
    return TA_OK;
}

static int mp3_enc_encode(TaContext* ctx, const int16_t* pcm, int in_samples,
                          uint8_t* out, int out_cap, int* out_bytes) {
    Mp3EncPriv* p = (Mp3EncPriv*)ctx->private_data;
    *out_bytes = 0;
    if (p->flushed) return ta_fail(ctx, TA_ERR_BAD_STATE, "encoder already flushed (EOF)");
    if (in_samples == 0) return TA_OK;
    if (in_samples % ctx->channels != 0) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "in_samples (%d) not a multiple of channels (%d)", in_samples, ctx->channels);
    }
    int per_ch = in_samples / ctx->channels;
    int nb;
    if (ctx->channels == 1) {
        /* LAME 的 interleaved 接口硬编码步长 2，仅适用双声道；单声道必须用 lame_encode_buffer */
        nb = lame_encode_buffer(p->gfp, (const short int*)pcm, NULL, per_ch, out, out_cap);
    } else {
        nb = lame_encode_buffer_interleaved(p->gfp, (short int*)pcm, per_ch, out, out_cap);
    }
    if (nb < 0) {
        return ta_fail(ctx, TA_ERR_ENCODE_FAILED, "lame_encode_buffer failed: %d (check out_capacity)", nb);
    }
    *out_bytes = nb;
    return TA_OK;
}

static int mp3_enc_flush(TaContext* ctx, uint8_t* out, int out_cap, int* out_bytes) {
    Mp3EncPriv* p = (Mp3EncPriv*)ctx->private_data;
    *out_bytes = 0;
    if (p->flushed) return TA_OK;
    int nb = lame_encode_flush(p->gfp, out, out_cap);
    if (nb < 0) {
        return ta_fail(ctx, TA_ERR_ENCODE_FAILED, "lame_encode_flush failed: %d", nb);
    }
    p->flushed = 1;
    *out_bytes = nb;
    return TA_OK;
}

static int mp3_enc_get_data(TaContext* ctx, int param_id, uint8_t* data, int* size) {
    Mp3EncPriv* p = (Mp3EncPriv*)ctx->private_data;
    if (param_id != TA_PARAM_HEADER_DATA || !p || !p->gfp) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "unsupported MP3 encoder data param");
    }
    id3tag_init(p->gfp);
    id3tag_add_v2(p->gfp);
    size_t cap = (size_t)(*size);
    size_t n = lame_get_id3v2_tag(p->gfp, data, cap);
    if (n > cap) {
        *size = (int)n;
        return data ? ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "ID3v2 tag needs %d bytes", (int)n) : TA_OK;
    }
    *size = (int)n;
    return TA_OK;
}

static void mp3_enc_destroy(TaContext* ctx) {
    Mp3EncPriv* p = (Mp3EncPriv*)ctx->private_data;
    if (!p) return;
    if (p->gfp) lame_close(p->gfp);
    free(p);
    ctx->private_data = NULL;
}

int create_mp3_enc_context(TaContext* ctx) {
    Mp3EncPriv* p = (Mp3EncPriv*)calloc(1, sizeof(Mp3EncPriv));
    if (!p) return TA_ERR_OUT_OF_MEMORY;
    ctx->private_data = p;
    ctx->open = mp3_enc_open;
    ctx->destroy_private = mp3_enc_destroy;
    ctx->encode_stream = mp3_enc_encode;
    ctx->flush_encoder = mp3_enc_flush;
    ctx->get_data = mp3_enc_get_data;
    return TA_OK;
}
#else
int create_mp3_enc_context(TaContext* ctx) {
    (void)ctx;
    return TA_ERR_NOT_SUPPORTED;
}
#endif

/* ============================ MP3 Decoder (minimp3) ============================ */

typedef struct {
    mp3dec_t dec;
    TaByteFifo in;
    TaShortFifo pcm;
    short frame_buf[MINIMP3_MAX_SAMPLES_PER_FRAME];
    int stream_hz;
    int stream_channels;
    int first_frame_seen;
} Mp3DecPriv;

#define MP3_PCM_BACKLOG_LIMIT ((size_t)4 * 1024 * 1024)

/* Returns frame byte length for a valid MPEG Layer III header at h (4 bytes), or 0 if invalid. */
static int l3_frame_bytes(const uint8_t* h) {
    static const int br_v1_l3[14] = {32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
    static const int br_v2_l3[14] = {8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160};
    static const int sr_base[3] = {44100, 48000, 32000};

    if (h[0] != 0xFF || (h[1] & 0xE0) != 0xE0) return 0;
    if (((h[1] >> 1) & 3) != 1) return 0;          /* Layer III only */
    int ver = (h[1] >> 3) & 3;                     /* 3=MPEG1, 2=MPEG2, 0=MPEG2.5 */
    if (ver == 1) return 0;                        /* reserved version */
    int br_idx = (h[2] >> 4) & 15;
    int sr_idx = (h[2] >> 2) & 3;
    if (br_idx == 0 || br_idx == 15 || sr_idx == 3) return 0; /* skip free-format / invalid */

    int kbps = (ver == 3) ? br_v1_l3[br_idx - 1] : br_v2_l3[br_idx - 1];
    int div = (ver == 3) ? 1 : (ver == 2 ? 2 : 4);
    int sr = sr_base[sr_idx] / div;
    long mult = (ver == 3) ? 144000L : 72000L;
    int padding = (h[2] >> 1) & 1;
    int frame_bytes = (int)(mult * kbps / sr) + padding;
    return frame_bytes >= 8 ? frame_bytes : 0;
}

/* Pumps complete MP3 frames from input FIFO into PCM FIFO. Partial frames stay in input FIFO. */
static int mp3_dec_pump(Mp3DecPriv* p) {
    while (p->in.size >= 4 && p->pcm.size < MP3_PCM_BACKLOG_LIMIT) {
        uint8_t* buf = p->in.data + p->in.head;
        int sync_off = -1;
        for (size_t i = 0; i + 4 <= p->in.size; i++) {
            if (l3_frame_bytes(buf + i) > 0) { sync_off = (int)i; break; }
        }
        if (sync_off < 0) {
            /* Keep last 3 bytes in case they are the start of a split sync header */
            size_t keep = p->in.size < 3 ? p->in.size : 3;
            ta_bfifo_consume(&p->in, p->in.size - keep);
            mp3dec_init(&p->dec);
            break;
        }
        if (sync_off > 0) {
            ta_bfifo_consume(&p->in, (size_t)sync_off);
            buf = p->in.data + p->in.head;
            mp3dec_init(&p->dec);
        }
        int frame_bytes = l3_frame_bytes(buf);
        if ((int)p->in.size < frame_bytes) {
            break; /* incomplete frame — wait for more input bytes */
        }

        mp3dec_frame_info_t info;
        memset(&info, 0, sizeof(info));
        int samples = mp3dec_decode_frame(&p->dec, buf, frame_bytes, p->frame_buf, &info);
        int consumed = (info.frame_bytes > 0) ? info.frame_bytes : frame_bytes;
        if (consumed > (int)p->in.size) consumed = (int)p->in.size;
        ta_bfifo_consume(&p->in, (size_t)consumed);

        if (info.hz > 0 && info.channels > 0) {
            p->stream_hz = info.hz;
            p->stream_channels = info.channels;
            p->first_frame_seen = 1;
        }
        if (samples > 0 && info.channels > 0) {
            int total = samples * info.channels;
            int r = ta_sfifo_push(&p->pcm, p->frame_buf, (size_t)total);
            if (r != TA_OK) return r;
        }
    }
    return TA_OK;
}

static int mp3_dec_open(TaContext* ctx) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    mp3dec_init(&p->dec);
    p->stream_hz = ctx->sample_rate;
    p->stream_channels = ctx->channels;
    return TA_OK;
}

static int mp3_dec_reset(TaContext* ctx) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    mp3dec_init(&p->dec);
    ta_bfifo_clear(&p->in);
    ta_sfifo_clear(&p->pcm);
    p->first_frame_seen = 0;
    p->stream_hz = ctx->sample_rate;
    p->stream_channels = ctx->channels;
    return TA_OK;
}

static void mp3_dec_destroy(TaContext* ctx) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    if (!p) return;
    ta_bfifo_free(&p->in);
    ta_sfifo_free(&p->pcm);
    free(p);
    ctx->private_data = NULL;
}

static int mp3_dec_feed(TaContext* ctx, const uint8_t* data, int size) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    if (size > 0) {
        int r = ta_bfifo_push(&p->in, data, (size_t)size);
        if (r != TA_OK) return ta_fail(ctx, r, "failed to buffer MP3 input (%d bytes)", size);
    }
    return mp3_dec_pump(p);
}

static int mp3_dec_decode_stream(TaContext* ctx, const uint8_t* data, int size,
                                 int16_t* out_pcm, int out_cap, int* out_samples) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    *out_samples = 0;
    if (out_cap < 0) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "negative out_capacity");
    int r = mp3_dec_feed(ctx, data, size);
    if (r != TA_OK) return ta_fail(ctx, r, "MP3 decode failed (out of memory)");
    if (out_pcm && out_cap > 0) {
        *out_samples = ta_sfifo_pop(&p->pcm, out_pcm, out_cap);
    }
    return TA_OK;
}

static int mp3_dec_read_pcm(TaContext* ctx, int16_t* out_pcm, int out_cap, int* out_samples) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    *out_samples = 0;
    if (!out_pcm || out_cap <= 0) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid PCM output buffer");
    }
    int r = mp3_dec_pump(p);
    if (r != TA_OK) return ta_fail(ctx, r, "MP3 decode failed (out of memory)");
    *out_samples = ta_sfifo_pop(&p->pcm, out_pcm, out_cap);
    return TA_OK;
}

static int mp3_dec_get_param(TaContext* ctx, int param_id, int* value) {
    Mp3DecPriv* p = (Mp3DecPriv*)ctx->private_data;
    switch (param_id) {
        case TA_PARAM_PCM_AVAILABLE: *value = (int)p->pcm.size; return TA_OK;
        case TA_PARAM_PCM_PENDING: *value = 0; return TA_OK;
        case TA_PARAM_SAMPLE_RATE: *value = p->first_frame_seen ? p->stream_hz : ctx->sample_rate; return TA_OK;
        case TA_PARAM_CHANNELS: *value = p->first_frame_seen ? p->stream_channels : ctx->channels; return TA_OK;
        default: return TA_ERR_INVALID_PARAM;
    }
}

int create_mp3_dec_context(TaContext* ctx) {
    Mp3DecPriv* p = (Mp3DecPriv*)calloc(1, sizeof(Mp3DecPriv));
    if (!p) return TA_ERR_OUT_OF_MEMORY;
    ctx->private_data = p;
    ctx->open = mp3_dec_open;
    ctx->reset = mp3_dec_reset;
    ctx->destroy_private = mp3_dec_destroy;
    ctx->decode_stream = mp3_dec_decode_stream;
    ctx->read_pcm = mp3_dec_read_pcm;
    ctx->get_param = mp3_dec_get_param;
    return TA_OK;
}

int create_mp3_context(TaContext* ctx) {
    if (ctx->direction == TA_DIR_ENCODE) {
#ifdef TA_WITH_LAME
        return create_mp3_enc_context(ctx);
#else
        return ta_fail(ctx, TA_ERR_NOT_SUPPORTED, "MP3 encoding not compiled (libmp3lame disabled)");
#endif
    }
    return create_mp3_dec_context(ctx);
}
