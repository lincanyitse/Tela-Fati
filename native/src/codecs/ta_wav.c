#include "../ta_internal.h"

#include <string.h>

static void write_le16(uint8_t* buf, uint16_t v) {
    buf[0] = (uint8_t)(v & 0xFF);
    buf[1] = (uint8_t)((v >> 8) & 0xFF);
}

static void write_le32(uint8_t* buf, uint32_t v) {
    buf[0] = (uint8_t)(v & 0xFF);
    buf[1] = (uint8_t)((v >> 8) & 0xFF);
    buf[2] = (uint8_t)((v >> 16) & 0xFF);
    buf[3] = (uint8_t)((v >> 24) & 0xFF);
}

int wav_generate_header(int sample_rate, int channels, int data_size, uint8_t* out, int out_cap) {
    if (sample_rate <= 0 || channels <= 0 || data_size < 0) return TA_ERR_INVALID_PARAM;
    if (!out || out_cap < 44) return TA_ERR_BUFFER_TOO_SMALL;

    memcpy(out, "RIFF", 4);
    write_le32(out + 4, (uint32_t)(36 + data_size));
    memcpy(out + 8, "WAVE", 4);
    memcpy(out + 12, "fmt ", 4);
    write_le32(out + 16, 16);
    write_le16(out + 20, 1);
    write_le16(out + 22, (uint16_t)channels);
    write_le32(out + 24, (uint32_t)sample_rate);
    write_le32(out + 28, (uint32_t)(sample_rate * channels * 2));
    write_le16(out + 32, (uint16_t)(channels * 2));
    write_le16(out + 34, 16);
    memcpy(out + 36, "data", 4);
    write_le32(out + 40, (uint32_t)data_size);
    return 44;
}

static int wav_open(TaContext* ctx) {
    ctx->frame_size_samples = ctx->sample_rate * ctx->frame_duration_ms / 1000;
    return TA_OK;
}

static int wav_pass_encode(TaContext* ctx, const int16_t* pcm, int in_samples,
                           uint8_t* out, int out_cap, int* out_bytes) {
    int bytes = in_samples * 2;
    if (out_cap < bytes) {
        *out_bytes = bytes;
        return ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "PCM buffer too small (%d < %d)", out_cap, bytes);
    }
    memcpy(out, pcm, (size_t)bytes);
    *out_bytes = bytes;
    return TA_OK;
}

static int wav_pass_decode(TaContext* ctx, const uint8_t* data, int size,
                           int16_t* out_pcm, int out_cap, int* out_samples) {
    int samples = size / 2;
    if (out_cap < samples) {
        *out_samples = samples;
        return ta_fail(ctx, TA_ERR_BUFFER_TOO_SMALL, "PCM buffer too small (%d < %d)", out_cap, samples);
    }
    memcpy(out_pcm, data, (size_t)(samples * 2));
    *out_samples = samples;
    return TA_OK;
}

static int wav_get_data(TaContext* ctx, int param_id, uint8_t* data, int* size) {
    if (param_id != TA_PARAM_HEADER_DATA) return TA_ERR_INVALID_PARAM;
    if (!data || *size < 44) {
        *size = 44;
        return data ? TA_ERR_BUFFER_TOO_SMALL : TA_OK;
    }
    int r = wav_generate_header(ctx->sample_rate, ctx->channels, 0, data, *size);
    if (r < 0) return r;
    *size = 44;
    return TA_OK;
}

int create_wav_context(TaContext* ctx) {
    ctx->open = wav_open;
    ctx->encode_packet = wav_pass_encode;
    ctx->decode_packet = wav_pass_decode;
    ctx->get_data = wav_get_data;
    return TA_OK;
}
