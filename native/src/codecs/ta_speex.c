#include "../ta_internal.h"

#include <speex/speex.h>
#include <speex/speex_header.h>
#include <speex/speex_preprocess.h>

#include <stdlib.h>
#include <string.h>

typedef struct {
    void* enc_state;
    void* dec_state;
    SpeexBits enc_bits;
    SpeexBits dec_bits;
    int bits_enc_init;
    int bits_dec_init;
    int frame_size; /* samples per channel (mono) */
    SpeexPreprocessState* pre;
    int16_t* scratch;
} SpeexPriv;

static int speex_mode_id_for_rate(int rate) {
    if (rate <= 8000) return SPEEX_MODEID_NB;
    if (rate <= 16000) return SPEEX_MODEID_WB;
    return SPEEX_MODEID_UWB;
}

static void speex_apply_preprocess_ctls(SpeexPreprocessState* pre, TaContext* ctx) {
    if (!pre) return;
    int on = ctx->denoise ? 1 : 0;
    speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_DENOISE, &on);
    on = ctx->agc ? 1 : 0;
    speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_AGC, &on);
    if (ctx->vad) {
        on = 1;
        speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_VAD, &on);
    }
}

static int speex_open(TaContext* ctx) {
    if (ctx->channels != 1) {
        return ta_fail(ctx, TA_ERR_NOT_SUPPORTED, "Speex encoder/decoder supports mono (channels=1); got %d", ctx->channels);
    }
    SpeexPriv* p = (SpeexPriv*)ctx->private_data;
    const SpeexMode* mode = speex_lib_get_mode(speex_mode_id_for_rate(ctx->sample_rate));
    if (!mode) return ta_fail(ctx, TA_ERR_INIT_FAILED, "speex_lib_get_mode returned NULL");

    if (ctx->direction == TA_DIR_ENCODE) {
        p->enc_state = speex_encoder_init(mode);
        if (!p->enc_state) return ta_fail(ctx, TA_ERR_INIT_FAILED, "speex_encoder_init failed");
        speex_bits_init(&p->enc_bits);
        p->bits_enc_init = 1;
        speex_encoder_ctl(p->enc_state, SPEEX_GET_FRAME_SIZE, &p->frame_size);
    } else {
        p->dec_state = speex_decoder_init(mode);
        if (!p->dec_state) return ta_fail(ctx, TA_ERR_INIT_FAILED, "speex_decoder_init failed");
        speex_bits_init(&p->dec_bits);
        p->bits_dec_init = 1;
        speex_decoder_ctl(p->dec_state, SPEEX_GET_FRAME_SIZE, &p->frame_size);
    }

    ctx->frame_size_samples = p->frame_size;
    ctx->frame_duration_ms = (p->frame_size * 1000) / ctx->sample_rate;

    if (p->enc_state) {
        if (ctx->vbr == 1 || (ctx->vbr == -1 && ctx->vbr_quality > 0)) {
            int vbr = 1;
            speex_encoder_ctl(p->enc_state, SPEEX_SET_VBR, &vbr);
            float q = (float)(ctx->vbr_quality >= 0 ? ctx->vbr_quality : 8);
            speex_encoder_ctl(p->enc_state, SPEEX_SET_VBR_QUALITY, &q);
        } else {
            int q = ctx->quality >= 0 && ctx->quality <= 10 ? ctx->quality : 8;
            speex_encoder_ctl(p->enc_state, SPEEX_SET_QUALITY, &q);
        }
        if (ctx->bitrate > 0) {
            int br = ctx->bitrate;
            speex_encoder_ctl(p->enc_state, SPEEX_SET_ABR, &br);
        }
        if (ctx->denoise || ctx->agc || ctx->vad) {
            p->pre = speex_preprocess_state_init(p->frame_size, ctx->sample_rate);
            if (p->pre) speex_apply_preprocess_ctls(p->pre, ctx);
            p->scratch = (int16_t*)malloc((size_t)p->frame_size * sizeof(int16_t));
            if (!p->scratch) return ta_fail(ctx, TA_ERR_OUT_OF_MEMORY, "out of memory allocating speex scratch");
        }
    }
    return TA_OK;
}

static int speex_reset(TaContext* ctx) {
    SpeexPriv* p = (SpeexPriv*)ctx->private_data;
    if (p->bits_enc_init) speex_bits_reset(&p->enc_bits);
    if (p->bits_dec_init) speex_bits_reset(&p->dec_bits);
    return TA_OK;
}

static void speex_destroy_priv(TaContext* ctx) {
    SpeexPriv* p = (SpeexPriv*)ctx->private_data;
    if (!p) return;
    if (p->enc_state) speex_encoder_destroy(p->enc_state);
    if (p->dec_state) speex_decoder_destroy(p->dec_state);
    if (p->pre) speex_preprocess_state_destroy(p->pre);
    if (p->bits_enc_init) speex_bits_destroy(&p->enc_bits);
    if (p->bits_dec_init) speex_bits_destroy(&p->dec_bits);
    free(p->scratch);
    free(p);
    ctx->private_data = NULL;
}

static int speex_encode_packet(TaContext* ctx, const int16_t* pcm, int in_samples,
                               uint8_t* out, int out_cap, int* out_bytes) {
    SpeexPriv* p = (SpeexPriv*)ctx->private_data;
    if (in_samples != p->frame_size) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "Speex expects exact frame of %d samples, got %d",
                       p->frame_size, in_samples);
    }
    const int16_t* src = pcm;
    if (p->pre && p->scratch) {
        memcpy(p->scratch, pcm, (size_t)p->frame_size * sizeof(int16_t));
        speex_preprocess_run(p->pre, (spx_int16_t*)p->scratch);
        src = p->scratch;
    }

    speex_bits_reset(&p->enc_bits);
    speex_encode_int(p->enc_state, (spx_int16_t*)src, &p->enc_bits);
    int nb = speex_bits_nbytes(&p->enc_bits);
    int need = nb + (ctx->add_length_header ? 1 : 0);
    if (out_cap < need) {
        *out_bytes = need;
        return ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "Speex output buffer too small: need %d, cap %d", need, out_cap);
    }
    if (ctx->add_length_header) {
        if (nb >= 255) return ta_fail(ctx, TA_ERR_ENCODE_FAILED, "Speex packet too large for 1-byte length header");
        out[0] = (uint8_t)nb;
        speex_bits_write(&p->enc_bits, (char*)(out + 1), out_cap - 1);
    } else {
        speex_bits_write(&p->enc_bits, (char*)out, out_cap);
    }
    *out_bytes = need;
    return TA_OK;
}

static int speex_decode_packet(TaContext* ctx, const uint8_t* data, int size,
                               int16_t* out_pcm, int out_cap, int* out_samples) {
    SpeexPriv* p = (SpeexPriv*)ctx->private_data;
    if (out_cap < p->frame_size) {
        *out_samples = p->frame_size;
        return ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "Speex PCM output too small: need %d samples, cap %d",
                       p->frame_size, out_cap);
    }
    if (ctx->strip_length_header != 0 && size > 1 && data[0] == (uint8_t)(size - 1)) {
        data++;
        size--;
    }
    speex_bits_reset(&p->dec_bits);
    speex_bits_read_from(&p->dec_bits, (char*)data, size);
    int ret = speex_decode_int(p->dec_state, &p->dec_bits, (spx_int16_t*)out_pcm);
    if (ret != 0) {
        return ta_fail(ctx, TA_ERR_DECODE_FAILED, "speex_decode_int failed: %d", ret);
    }
    *out_samples = p->frame_size;
    return TA_OK;
}

static int speex_set_param(TaContext* ctx, int param_id, int value) {
    SpeexPriv* p = (SpeexPriv*)ctx->private_data;
    if (!ctx->is_open || !p) return TA_OK;
    if (p->enc_state) {
        if (param_id == TA_PARAM_QUALITY && value >= 0 && value <= 10) {
            int q = value;
            speex_encoder_ctl(p->enc_state, SPEEX_SET_QUALITY, &q);
        } else if (param_id == TA_PARAM_VBR && (value == 0 || value == 1)) {
            int v = value;
            speex_encoder_ctl(p->enc_state, SPEEX_SET_VBR, &v);
        }
    }
    if (p->pre) {
        if (param_id == TA_PARAM_DENOISE || param_id == TA_PARAM_AGC || param_id == TA_PARAM_VAD) {
            speex_apply_preprocess_ctls(p->pre, ctx);
        }
    }
    return TA_OK;
}

static int speex_get_data(TaContext* ctx, int param_id, uint8_t* data, int* size) {
    if (param_id != TA_PARAM_HEADER_DATA) {
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "unsupported Speex data param %d", param_id);
    }
    SpeexHeader header;
    speex_init_header(&header, ctx->sample_rate, ctx->channels,
                      speex_lib_get_mode(speex_mode_id_for_rate(ctx->sample_rate)));
    int packet_size = 0;
    char* packet = speex_header_to_packet(&header, &packet_size);
    if (!packet || packet_size <= 0) {
        if (packet) speex_header_free(packet);
        return ta_fail(ctx, TA_ERR_UNKNOWN, "speex_header_to_packet failed");
    }
    if (!data || *size < packet_size) {
        *size = packet_size;
        speex_header_free(packet);
        return data ? ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "buffer too small for Speex header (%d bytes)", packet_size) : TA_OK;
    }
    memcpy(data, packet, (size_t)packet_size);
    *size = packet_size;
    speex_header_free(packet);
    return TA_OK;
}

int create_speex_context(TaContext* ctx) {
    SpeexPriv* p = (SpeexPriv*)calloc(1, sizeof(SpeexPriv));
    if (!p) return TA_ERR_OUT_OF_MEMORY;
    ctx->private_data = p;
    ctx->open = speex_open;
    ctx->reset = speex_reset;
    ctx->destroy_private = speex_destroy_priv;
    ctx->encode_packet = speex_encode_packet;
    ctx->decode_packet = speex_decode_packet;
    ctx->set_param = speex_set_param;
    ctx->get_data = speex_get_data;
    return TA_OK;
}
