#ifndef TA_INTERNAL_H
#define TA_INTERNAL_H

#include "tela_audio.h"
#include <stddef.h>
#include <stdint.h>
#include <stdarg.h>

#define TA_CODEC_MAGIC 0x54414f44u  /* 'TAOD' */
#define TA_RESAMP_MAGIC 0x54415253u /* 'TARS' */

typedef struct {
    int16_t* data;
    size_t head;   /* offset in elements */
    size_t size;   /* valid elements */
    size_t cap;    /* allocated elements */
} TaShortFifo;

typedef struct {
    uint8_t* data;
    size_t head;
    size_t size;
    size_t cap;
} TaByteFifo;

/* Returns TA_OK or TA_ERR_OUT_OF_MEMORY */
int ta_sfifo_push(TaShortFifo* f, const int16_t* src, size_t n);
/* Pops up to max_n elements; returns number popped */
int ta_sfifo_pop(TaShortFifo* f, int16_t* dst, int max_n);
void ta_sfifo_clear(TaShortFifo* f);
void ta_sfifo_free(TaShortFifo* f);

int ta_bfifo_push(TaByteFifo* f, const uint8_t* src, size_t n);
void ta_bfifo_consume(TaByteFifo* f, size_t n);
void ta_bfifo_clear(TaByteFifo* f);
void ta_bfifo_free(TaByteFifo* f);

typedef struct TaContext {
    uint32_t magic;
    int codec_type;
    int direction;

    int sample_rate;
    int out_sample_rate;
    int channels;
    int bitrate;
    int frame_duration_ms;
    int frame_size_samples; /* per channel */
    int vbr_quality;
    int complexity;
    int vbr;
    int denoise;
    int agc;
    int dereverb;
    int vad;
    int quality; /* speex 0..10 */
    int application; /* 0=VOIP, 1=AUDIO, 2=LOWDELAY */
    int opus_signal; /* 0=AUTO, 1=VOICE, 2=MUSIC */
    int strip_length_header; /* 0 off(default), 1 or -1 strip 1-byte header when byte0 == size-1 */
    int add_length_header;

    int is_open;
    char last_error[512];
    void* private_data;

    int (*open)(struct TaContext* ctx);
    int (*reset)(struct TaContext* ctx);
    void (*destroy_private)(struct TaContext* ctx);

    int (*encode_packet)(struct TaContext* ctx, const int16_t* pcm, int in_samples,
                         uint8_t* out, int out_cap, int* out_bytes);
    int (*decode_packet)(struct TaContext* ctx, const uint8_t* data, int size,
                         int16_t* out_pcm, int out_cap, int* out_samples);
    int (*decode_fec)(struct TaContext* ctx, const uint8_t* data, int size,
                      int16_t* out_pcm, int out_cap, int* out_samples);

    int (*encode_stream)(struct TaContext* ctx, const int16_t* pcm, int in_samples,
                         uint8_t* out, int out_cap, int* out_bytes);
    int (*flush_encoder)(struct TaContext* ctx, uint8_t* out, int out_cap, int* out_bytes);
    int (*decode_stream)(struct TaContext* ctx, const uint8_t* data, int size,
                         int16_t* out_pcm, int out_cap, int* out_samples);
    int (*read_pcm)(struct TaContext* ctx, int16_t* out_pcm, int out_cap, int* out_samples);

    int (*process_pcm)(struct TaContext* ctx, const int16_t* in_pcm, int in_samples,
                       int16_t* out_pcm, int out_cap, int* out_samples);

    int (*set_param)(struct TaContext* ctx, int param_id, int value);
    int (*get_param)(struct TaContext* ctx, int param_id, int* value);
    int (*get_data)(struct TaContext* ctx, int param_id, uint8_t* data, int* size);
} TaContext;

int ta_fail(TaContext* ctx, int code, const char* fmt, ...);
TaContext* ta_ctx(TelaHandle h); /* NULL if invalid handle or wrong magic */

int create_opus_context(TaContext* ctx);
int create_speex_context(TaContext* ctx);
int create_mp3_context(TaContext* ctx);
int create_wav_context(TaContext* ctx);
int create_preprocess_context(TaContext* ctx);

int wav_generate_header(int sample_rate, int channels, int data_size, uint8_t* out, int out_cap);

#endif /* TA_INTERNAL_H */
