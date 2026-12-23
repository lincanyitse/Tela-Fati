#include "../ta_internal.h"

#include <opus/opus.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    OpusEncoder* enc;
    OpusDecoder* dec;
} OpusPriv;

static int opus_valid_rate(int rate) {
    return rate == 8000 || rate == 12000 || rate == 16000 || rate == 24000 || rate == 48000;
}

static int opus_app_from_param(int app) {
    switch (app) {
        case 1: return OPUS_APPLICATION_AUDIO;
        case 2: return OPUS_APPLICATION_RESTRICTED_LOWDELAY;
        default: return OPUS_APPLICATION_VOIP;
    }
}

static void opus_apply_encoder_ctls(TaContext* ctx, OpusEncoder* enc) {
    if (ctx->bitrate > 0) opus_encoder_ctl(enc, OPUS_SET_BITRATE(ctx->bitrate));
    if (ctx->complexity >= 0 && ctx->complexity <= 10) opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(ctx->complexity));
    if (ctx->vbr == 0 || ctx->vbr == 1) opus_encoder_ctl(enc, OPUS_SET_VBR(ctx->vbr));
    if (ctx->opus_signal == 1) opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    else if (ctx->opus_signal == 2) opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
}

static int opus_open(TaContext* ctx) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    if (!opus_valid_rate(ctx->sample_rate)) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "opus sample_rate must be 8000/12000/16000/24000/48000, got %d", ctx->sample_rate);
    }
    int err = OPUS_OK;
    if (ctx->direction == TA_DIR_ENCODE) {
        p->enc = opus_encoder_create(ctx->sample_rate, ctx->channels, opus_app_from_param(ctx->application), &err);
        if (err != OPUS_OK || !p->enc) {
            return ta_fail(ctx, TA_ERR_INIT_FAILED, "opus_encoder_create failed: %s", opus_strerror(err));
        }
        opus_apply_encoder_ctls(ctx, p->enc);
        if (ctx->frame_size_samples <= 0) {
            ctx->frame_size_samples = (ctx->sample_rate * ctx->frame_duration_ms) / 1000;
        }
        ctx->frame_duration_ms = (ctx->frame_size_samples * 1000) / ctx->sample_rate;
        ctx->bitrate = 0;
        opus_encoder_ctl(p->enc, OPUS_GET_BITRATE(&ctx->bitrate));
    } else {
        p->dec = opus_decoder_create(ctx->sample_rate, ctx->channels, &err);
        if (err != OPUS_OK || !p->dec) {
            return ta_fail(ctx, TA_ERR_INIT_FAILED, "opus_decoder_create failed: %s", opus_strerror(err));
        }
        if (ctx->frame_size_samples <= 0) {
            ctx->frame_size_samples = (ctx->sample_rate * ctx->frame_duration_ms) / 1000;
        }
        ctx->frame_duration_ms = (ctx->frame_size_samples * 1000) / ctx->sample_rate;
    }
    return TA_OK;
}

static int opus_reset(TaContext* ctx) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    if (p->enc) opus_encoder_ctl(p->enc, OPUS_RESET_STATE);
    if (p->dec) opus_decoder_ctl(p->dec, OPUS_RESET_STATE);
    return TA_OK;
}

static void opus_destroy_priv(TaContext* ctx) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    if (!p) return;
    if (p->enc) opus_encoder_destroy(p->enc);
    if (p->dec) opus_decoder_destroy(p->dec);
    free(p);
    ctx->private_data = NULL;
}

static int opus_encode_packet(TaContext* ctx, const int16_t* pcm, int in_samples,
                              uint8_t* out, int out_cap, int* out_bytes) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    if (in_samples % ctx->channels != 0) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "in_samples (%d) not a multiple of channels (%d)", in_samples, ctx->channels);
    }
    int frame_size = in_samples / ctx->channels;
    opus_int32 nb = opus_encode(p->enc, (const opus_int16*)pcm, frame_size, out, out_cap);
    if (nb < 0) {
        return ta_fail(ctx, TA_ERR_ENCODE_FAILED, "opus_encode failed: %s (%d)", opus_strerror((int)nb), (int)nb);
    }
    *out_bytes = (int)nb;
    return TA_OK;
}

static int opus_decode_common(TaContext* ctx, const uint8_t* data, int size, int fec,
                              int16_t* out_pcm, int out_cap, int* out_samples) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    int max_per_ch = out_cap / ctx->channels;
    if (max_per_ch <= 0) return ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "output PCM buffer too small");
    int n;
    if (!data || size <= 0) {
        n = opus_decode(p->dec, NULL, 0, (opus_int16*)out_pcm, max_per_ch, 0);
    } else {
        n = opus_decode(p->dec, data, size, (opus_int16*)out_pcm, max_per_ch, fec);
    }
    if (n < 0) {
        return ta_fail(ctx, TA_ERR_DECODE_FAILED, "opus_decode failed: %s (%d)", opus_strerror(n), n);
    }
    *out_samples = n * ctx->channels;
    return TA_OK;
}

static int opus_decode_packet(TaContext* ctx, const uint8_t* data, int size,
                              int16_t* out_pcm, int out_cap, int* out_samples) {
    return opus_decode_common(ctx, data, size, 0, out_pcm, out_cap, out_samples);
}

static int opus_decode_fec(TaContext* ctx, const uint8_t* data, int size,
                           int16_t* out_pcm, int out_cap, int* out_samples) {
    return opus_decode_common(ctx, data, size, 1, out_pcm, out_cap, out_samples);
}

static int opus_set_param(TaContext* ctx, int param_id, int value) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    if (!ctx->is_open || !p || !p->enc) return TA_OK;
    if (param_id == TA_PARAM_BITRATE && value > 0) {
        opus_encoder_ctl(p->enc, OPUS_SET_BITRATE(value));
    } else if (param_id == TA_PARAM_COMPLEXITY && value >= 0 && value <= 10) {
        opus_encoder_ctl(p->enc, OPUS_SET_COMPLEXITY(value));
    } else if (param_id == TA_PARAM_VBR && (value == 0 || value == 1)) {
        opus_encoder_ctl(p->enc, OPUS_SET_VBR(value));
    }
    return TA_OK;
}

static int opus_get_param(TaContext* ctx, int param_id, int* value) {
    OpusPriv* p = (OpusPriv*)ctx->private_data;
    if (param_id == TA_PARAM_LOOKAHEAD && p && p->enc) {
        opus_int32 ls = 0;
        opus_encoder_ctl(p->enc, OPUS_GET_LOOKAHEAD(&ls));
        *value = (int)ls;
        return TA_OK;
    }
    if (param_id == TA_PARAM_BITRATE && p && p->enc) {
        opus_int32 br = 0;
        opus_encoder_ctl(p->enc, OPUS_GET_BITRATE(&br));
        *value = (int)br;
        return TA_OK;
    }
    return TA_ERR_INVALID_PARAM;
}

int create_opus_context(TaContext* ctx) {
    OpusPriv* p = (OpusPriv*)calloc(1, sizeof(OpusPriv));
    if (!p) return TA_ERR_OUT_OF_MEMORY;
    ctx->private_data = p;
    ctx->open = opus_open;
    ctx->reset = opus_reset;
    ctx->destroy_private = opus_destroy_priv;
    ctx->encode_packet = opus_encode_packet;
    ctx->decode_packet = opus_decode_packet;
    ctx->decode_fec = opus_decode_fec;
    ctx->set_param = opus_set_param;
    ctx->get_param = opus_get_param;
    return TA_OK;
}
