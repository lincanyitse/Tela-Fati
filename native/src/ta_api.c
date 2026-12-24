#include "ta_internal.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void ta_defaults(TaContext* ctx, int codec_type, int direction) {
    ctx->codec_type = codec_type;
    ctx->direction = direction;
    ctx->channels = 1;
    ctx->frame_duration_ms = 20;
    ctx->vbr_quality = -1;
    ctx->complexity = -1;
    ctx->vbr = -1;
    ctx->quality = 8;
    ctx->strip_length_header = 0;

    switch (codec_type) {
        case TA_CODEC_OPUS:   ctx->sample_rate = 48000; break;
        case TA_CODEC_MP3:    ctx->sample_rate = 44100; ctx->channels = (direction == TA_DIR_ENCODE ? 2 : 1); break;
        case TA_CODEC_SPEEX:  ctx->sample_rate = 16000; break;
        case TA_CODEC_WAV:    ctx->sample_rate = 16000; break;
        case TA_CODEC_PREPROCESS: ctx->sample_rate = 16000; ctx->denoise = 1; break;
        default:              ctx->sample_rate = 16000; break;
    }
    ctx->out_sample_rate = 0;
}

TA_API int ta_abi_version(void) { return TA_ABI_VERSION; }
TA_API const char* ta_version(void) { return "1.0.0"; }

TA_API const char* ta_error_string(int code) {
    switch (code) {
        case TA_OK: return "success";
        case TA_ERR_UNKNOWN: return "unknown error";
        case TA_ERR_INVALID_PARAM: return "invalid parameter";
        case TA_ERR_INVALID_HANDLE: return "invalid or closed handle";
        case TA_ERR_INIT_FAILED: return "codec initialization failed";
        case TA_ERR_ENCODE_FAILED: return "encode failed";
        case TA_ERR_DECODE_FAILED: return "decode failed";
        case TA_ERR_BUFFER_TOO_SMALL: return "output buffer too small";
        case TA_ERR_NOT_SUPPORTED: return "feature not compiled or supported by codec";
        case TA_ERR_BAD_STATE: return "invalid handle state";
        case TA_ERR_OUT_OF_MEMORY: return "out of memory";
        default: return "unrecognized error code";
    }
}

TA_API int ta_has_codec(int codec_type, int direction) {
    switch (codec_type) {
        case TA_CODEC_OPUS: return 1;
        case TA_CODEC_WAV: return 1;
        case TA_CODEC_PREPROCESS: return 1;
        case TA_CODEC_MP3:
            if (direction == TA_DIR_ENCODE) {
#ifdef TA_WITH_LAME
                return 1;
#else
                return 0;
#endif
            }
            return 1;
        case TA_CODEC_SPEEX:
#ifdef TA_WITH_SPEEX
            return 1;
#else
            return 0;
#endif
        default: return 0;
    }
}

TA_API int ta_has_resample_backend(int backend) {
    switch (backend) {
        case TA_RESAMPLE_SOXR:
#ifdef TA_WITH_SOXR
            return 1;
#else
            return 0;
#endif
        case TA_RESAMPLE_SPEEXDSP:
#ifdef TA_WITH_SPEEXDSP
            return 1;
#else
            return 0;
#endif
        case TA_RESAMPLE_AUTO: {
#ifdef TA_WITH_SOXR
            return 1;
#elif defined(TA_WITH_SPEEXDSP)
            return 1;
#else
            return 0;
#endif
        }
        default: return 0;
    }
}

TA_API int ta_create(int codec_type, int direction, TelaHandle* out_handle) {
    if (!out_handle) return TA_ERR_INVALID_PARAM;
    *out_handle = NULL;
    if (direction != TA_DIR_ENCODE && direction != TA_DIR_DECODE) return TA_ERR_INVALID_PARAM;

    if (!ta_has_codec(codec_type, direction)) {
        return (codec_type >= TA_CODEC_OPUS && codec_type <= TA_CODEC_PREPROCESS)
                ? TA_ERR_NOT_SUPPORTED : TA_ERR_INVALID_PARAM;
    }

    TaContext* ctx = (TaContext*)calloc(1, sizeof(TaContext));
    if (!ctx) return TA_ERR_OUT_OF_MEMORY;
    ctx->magic = TA_CODEC_MAGIC;
    ta_defaults(ctx, codec_type, direction);

    int ret;
    switch (codec_type) {
        case TA_CODEC_OPUS: ret = create_opus_context(ctx); break;
        case TA_CODEC_SPEEX: ret = create_speex_context(ctx); break;
        case TA_CODEC_MP3: ret = create_mp3_context(ctx); break;
        case TA_CODEC_WAV: ret = create_wav_context(ctx); break;
        case TA_CODEC_PREPROCESS:
            if (direction != TA_DIR_ENCODE) { free(ctx); return TA_ERR_INVALID_PARAM; }
            ret = create_preprocess_context(ctx);
            break;
        default: ret = TA_ERR_INVALID_PARAM; break;
    }

    if (ret != TA_OK) {
        ctx->magic = 0;
        free(ctx);
        return ret;
    }
    *out_handle = (TelaHandle)ctx;
    return TA_OK;
}

static int ta_apply_common(TaContext* ctx, int param_id, int value) {
    switch (param_id) {
        case TA_PARAM_SAMPLE_RATE: ctx->sample_rate = value; return 1;
        case TA_PARAM_CHANNELS: ctx->channels = value; return 1;
        case TA_PARAM_BITRATE: ctx->bitrate = value; return 1;
        case TA_PARAM_OUT_SAMPLE_RATE: ctx->out_sample_rate = value; return 1;
        case TA_PARAM_FRAME_DURATION_MS: ctx->frame_duration_ms = value; ctx->frame_size_samples = 0; return 1;
        case TA_PARAM_FRAME_SIZE_SAMPLES: ctx->frame_size_samples = value; return 1;
        case TA_PARAM_VBR_QUALITY: ctx->vbr_quality = value; return 1;
        case TA_PARAM_COMPLEXITY: ctx->complexity = value; return 1;
        case TA_PARAM_VBR: ctx->vbr = value; return 1;
        case TA_PARAM_DENOISE: ctx->denoise = value; return 1;
        case TA_PARAM_AGC: ctx->agc = value; return 1;
        case TA_PARAM_DEREVERB: ctx->dereverb = value; return 1;
        case TA_PARAM_VAD: ctx->vad = value; return 1;
        case TA_PARAM_QUALITY: ctx->quality = value; return 1;
        case TA_PARAM_APPLICATION: ctx->application = value; return 1;
        case TA_PARAM_OPUS_SIGNAL: ctx->opus_signal = value; return 1;
        case TA_PARAM_STRIP_LENGTH_HEADER: ctx->strip_length_header = value; return 1;
        case TA_PARAM_ADD_LENGTH_HEADER: ctx->add_length_header = value; return 1;
        default: return 0;
    }
}

TA_API int ta_set_int(TelaHandle handle, int param_id, int value) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    ta_apply_common(ctx, param_id, value);
    if (ctx->set_param) {
        return ctx->set_param(ctx, param_id, value);
    }
    return TA_OK;
}

TA_API int ta_get_int(TelaHandle handle, int param_id, int* value) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx || !value) return ctx ? TA_ERR_INVALID_PARAM : TA_ERR_INVALID_HANDLE;
    if (ctx->get_param) {
        int ret = ctx->get_param(ctx, param_id, value);
        if (ret == TA_OK) return TA_OK;
        if (ret != TA_ERR_INVALID_PARAM) return ret;
    }
    switch (param_id) {
        case TA_PARAM_SAMPLE_RATE: *value = ctx->sample_rate; return TA_OK;
        case TA_PARAM_CHANNELS: *value = ctx->channels; return TA_OK;
        case TA_PARAM_BITRATE: *value = ctx->bitrate; return TA_OK;
        case TA_PARAM_OUT_SAMPLE_RATE: *value = ctx->out_sample_rate ? ctx->out_sample_rate : ctx->sample_rate; return TA_OK;
        case TA_PARAM_FRAME_DURATION_MS: *value = ctx->frame_duration_ms; return TA_OK;
        case TA_PARAM_FRAME_SIZE_SAMPLES: *value = ctx->frame_size_samples; return TA_OK;
        case TA_PARAM_FRAME_BYTES: *value = ctx->frame_size_samples * ctx->channels * 2; return TA_OK;
        case TA_PARAM_VBR_QUALITY: *value = ctx->vbr_quality; return TA_OK;
        case TA_PARAM_COMPLEXITY: *value = ctx->complexity; return TA_OK;
        case TA_PARAM_VBR: *value = ctx->vbr; return TA_OK;
        case TA_PARAM_QUALITY: *value = ctx->quality; return TA_OK;
        case TA_PARAM_PCM_AVAILABLE: *value = 0; return TA_OK;
        case TA_PARAM_PCM_PENDING: *value = 0; return TA_OK;
        default: return ta_fail(ctx, TA_ERR_INVALID_PARAM, "unsupported parameter id %d", param_id);
    }
}

TA_API int ta_set_data(TelaHandle handle, int param_id, const uint8_t* data, int size) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    (void)data;
    (void)size;
    return ta_fail(ctx, TA_ERR_INVALID_PARAM, "set_data not supported for param %d", param_id);
}

TA_API int ta_get_data(TelaHandle handle, int param_id, uint8_t* data, int* size) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx || !size) return ctx ? TA_ERR_INVALID_PARAM : TA_ERR_INVALID_HANDLE;
    if (ctx->get_data) return ctx->get_data(ctx, param_id, data, size);
    return ta_fail(ctx, TA_ERR_INVALID_PARAM, "get_data not supported for param %d", param_id);
}

TA_API int ta_open(TelaHandle handle) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (ctx->is_open) return ta_fail(ctx, TA_ERR_BAD_STATE, "handle already open");
    if (ctx->codec_type != TA_CODEC_MP3 || ctx->direction == TA_DIR_ENCODE) {
        if (ctx->sample_rate <= 0) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "sample_rate must be positive");
        if (ctx->channels <= 0 || ctx->channels > 2) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "channels must be 1 or 2");
    }
    if (ctx->out_sample_rate <= 0) ctx->out_sample_rate = ctx->sample_rate;
    if (ctx->frame_duration_ms <= 0) ctx->frame_duration_ms = 20;

    if (!ctx->open) return ta_fail(ctx, TA_ERR_BAD_STATE, "open not supported for this handle");
    int ret = ctx->open(ctx);
    if (ret == TA_OK) ctx->is_open = 1;
    return ret;
}

TA_API int ta_reset(TelaHandle handle) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open) return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not open");
    return ctx->reset ? ctx->reset(ctx) : TA_OK;
}

TA_API int ta_destroy(TelaHandle handle) {
    TaContext* ctx = (TaContext*)handle;
    if (!ctx) return TA_OK;
    if (ctx->magic != TA_CODEC_MAGIC) return TA_ERR_INVALID_HANDLE;
    if (ctx->destroy_private) ctx->destroy_private(ctx);
    ctx->magic = 0;
    ctx->is_open = 0;
    free(ctx);
    return TA_OK;
}

TA_API const char* ta_last_error(TelaHandle handle) {
    TaContext* ctx = ta_ctx(handle);
    if (ctx) return ctx->last_error[0] ? ctx->last_error : NULL;
    return "invalid or closed handle";
}

TA_API int ta_encode_packet(TelaHandle handle, const int16_t* pcm, int in_samples,
                            uint8_t* out, int out_capacity, int* out_bytes) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_ENCODE || !ctx->encode_packet)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not an open encoder");
    if (!pcm || !out || !out_bytes || in_samples <= 0 || out_capacity <= 0)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid encode_packet arguments");
    return ctx->encode_packet(ctx, pcm, in_samples, out, out_capacity, out_bytes);
}

TA_API int ta_decode_packet(TelaHandle handle, const uint8_t* data, int size,
                            int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_DECODE || !ctx->decode_packet)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not an open decoder");
    if (!out_pcm || !out_samples || out_capacity <= 0)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid decode_packet output arguments");
    if ((!data || size <= 0) && ctx->codec_type != TA_CODEC_OPUS)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "empty packet");
    return ctx->decode_packet(ctx, data, size, out_pcm, out_capacity, out_samples);
}

TA_API int ta_decode_fec(TelaHandle handle, const uint8_t* data, int size,
                         int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_DECODE || !ctx->decode_fec)
        return ta_fail(ctx, TA_ERR_NOT_SUPPORTED, "FEC not supported by this decoder");
    return ctx->decode_fec(ctx, data, size, out_pcm, out_capacity, out_samples);
}

TA_API int ta_encode_bound(TelaHandle handle, int in_samples) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx || in_samples < 0) return 0;
    if (ctx->codec_type == TA_CODEC_MP3) {
        int per_ch = ctx->channels > 0 ? (in_samples / ctx->channels) : in_samples;
        return per_ch * 5 / 4 + 7200;
    }
    if (in_samples > 0) return in_samples * 4 + 1024;
    return 4096;
}

TA_API int ta_encode_stream(TelaHandle handle, const int16_t* pcm, int in_samples,
                            uint8_t* out, int out_capacity, int* out_bytes) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_ENCODE || !ctx->encode_stream)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not an open stream encoder");
    if (!out || !out_bytes || out_capacity <= 0)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid output buffer");
    if (in_samples > 0 && !pcm)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "pcm is NULL");
    if (in_samples < 0)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "negative in_samples");
    return ctx->encode_stream(ctx, pcm, in_samples, out, out_capacity, out_bytes);
}

TA_API int ta_flush_encoder(TelaHandle handle, uint8_t* out, int out_capacity, int* out_bytes) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_ENCODE || !ctx->flush_encoder)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "flush not supported for this encoder");
    if (!out || !out_bytes || out_capacity <= 0)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid output buffer");
    return ctx->flush_encoder(ctx, out, out_capacity, out_bytes);
}

TA_API int ta_decode_stream(TelaHandle handle, const uint8_t* data, int size,
                            int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_DECODE || !ctx->decode_stream)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not an open stream decoder");
    if (size > 0 && !data) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "input data is NULL");
    if (size < 0) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "negative input size");
    return ctx->decode_stream(ctx, data, size, out_pcm, out_capacity, out_samples);
}

TA_API int ta_read_pcm(TelaHandle handle, int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || ctx->direction != TA_DIR_DECODE || !ctx->read_pcm)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not an open stream decoder");
    return ctx->read_pcm(ctx, out_pcm, out_capacity, out_samples);
}

TA_API int ta_process_pcm(TelaHandle handle, const int16_t* in_pcm, int in_samples,
                          int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaContext* ctx = ta_ctx(handle);
    if (!ctx) return TA_ERR_INVALID_HANDLE;
    if (!ctx->is_open || !ctx->process_pcm)
        return ta_fail(ctx, TA_ERR_BAD_STATE, "handle is not an open PCM processor");
    if (!out_samples || in_samples < 0 || out_capacity < 0)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid process_pcm counts");
    if (in_samples > 0 && !in_pcm)
        return ta_fail(ctx, TA_ERR_INVALID_PARAM, "in_pcm is NULL");
    return ctx->process_pcm(ctx, in_pcm, in_samples, out_pcm, out_capacity, out_samples);
}

TA_API int ta_wav_header(int sample_rate, int channels, int data_bytes, uint8_t* out, int out_capacity) {
    int r = wav_generate_header(sample_rate, channels, data_bytes, out, out_capacity);
    return r < 0 ? r : TA_OK;
}

TA_API int ta_encapsulate(int codec_type, int sample_rate, int channels,
                          const uint8_t* in_data, int in_size,
                          uint8_t* out_buffer, int out_capacity, int* out_size) {
    if (!out_size || !out_buffer || in_size < 0) return TA_ERR_INVALID_PARAM;
    if (codec_type == TA_CODEC_WAV) {
        if (out_capacity < in_size + 44) { *out_size = in_size + 44; return TA_ERR_BUFFER_TOO_SMALL; }
        int h = wav_generate_header(sample_rate, channels, in_size, out_buffer, out_capacity);
        if (h < 0) return h;
        if (in_size > 0 && in_data) memcpy(out_buffer + h, in_data, (size_t)in_size);
        *out_size = h + in_size;
        return TA_OK;
    }
    return TA_ERR_INVALID_PARAM;
}
