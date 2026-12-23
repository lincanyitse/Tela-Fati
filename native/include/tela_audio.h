#ifndef TELA_AUDIO_H
#define TELA_AUDIO_H

#ifdef __cplusplus
extern "C" {
#endif

#include <stdint.h>

#if defined(_WIN32)
    #ifdef TA_BUILDING_LIBRARY
        #define TA_API __declspec(dllexport)
    #else
        #define TA_API __declspec(dllimport)
    #endif
#else
    #define TA_API __attribute__((visibility("default")))
#endif

/* ABI version: major << 16 | minor << 8 | patch. Must match Java TelaAudioLibrary.ABI_VERSION. */
#define TA_ABI_VERSION 0x00010000

#define TA_CODEC_UNKNOWN     0
#define TA_CODEC_OPUS        1
#define TA_CODEC_MP3         2
#define TA_CODEC_SPEEX       3
#define TA_CODEC_WAV         4
#define TA_CODEC_PREPROCESS  5  /* SpeexDSP PCM->PCM denoise / AGC / dereverb / VAD */

#define TA_DIR_ENCODE 1
#define TA_DIR_DECODE 2

#define TA_RESAMPLE_AUTO      0  /* libsoxr when available, else SpeexDSP */
#define TA_RESAMPLE_SOXR      1
#define TA_RESAMPLE_SPEEXDSP  2

/* Parameter IDs */
enum {
    TA_PARAM_SAMPLE_RATE          = 1001, /* in/out Hz */
    TA_PARAM_CHANNELS             = 1002, /* in/out (MP3 decoder reports stream channels once opened/decoded) */
    TA_PARAM_BITRATE              = 1003, /* in/out bps */
    TA_PARAM_OUT_SAMPLE_RATE      = 1004, /* MP3 encoder resample-to rate (default: same as input sample rate) */

    TA_PARAM_FRAME_DURATION_MS    = 2001, /* in/out ms (Opus integer ms; derived from frame size for Speex) */
    TA_PARAM_FRAME_SIZE_SAMPLES   = 2002, /* in/out samples per channel per packet/frame (also accepts 2.5ms etc.) */
    TA_PARAM_FRAME_BYTES          = 2003, /* out: frame_size_samples * channels * 2 */
    TA_PARAM_LOOKAHEAD            = 2004, /* out: Opus encoder lookahead in samples at input sample rate */

    TA_PARAM_VBR_QUALITY          = 3001, /* Speex 0..10 (VBR), MP3 0..9 (LAME VBR q) */
    TA_PARAM_COMPLEXITY           = 3002, /* Opus 0..10 (-1 = libopus default) */
    TA_PARAM_VBR                  = 3003, /* 0=off(CBR), 1=on, -1=default */
    TA_PARAM_DENOISE              = 3004, /* Speex encoder / PREPROCESS: 0/1 */
    TA_PARAM_AGC                  = 3005, /* Speex encoder / PREPROCESS: 0/1 */
    TA_PARAM_DEREVERB             = 3006, /* PREPROCESS: 0/1 */
    TA_PARAM_VAD                  = 3007, /* PREPROCESS: 0/1 */
    TA_PARAM_QUALITY              = 3008, /* Speex CBR quality 0..10 (default 8) */

    TA_PARAM_APPLICATION          = 4001, /* Opus: 0=VOIP(default), 1=AUDIO, 2=RESTRICTED_LOWDELAY */
    TA_PARAM_OPUS_SIGNAL          = 4002, /* Opus: 0=AUTO(default), 1=VOICE, 2=MUSIC */
    TA_PARAM_HEADER_DATA          = 4003, /* get_data: Speex header packet or MP3 ID3v2 tag */
    TA_PARAM_STRIP_LENGTH_HEADER  = 4004, /* Speex decode: 0=never strip(default), 1 or -1=strip 1-byte header when byte0 == size-1 */
    TA_PARAM_ADD_LENGTH_HEADER    = 4005, /* Speex encode: 0=raw(default), 1=prepend 1-byte payload length */

    TA_PARAM_PCM_AVAILABLE        = 5001, /* out: decoded int16 sample values buffered and ready to read */
    TA_PARAM_PCM_PENDING          = 5002  /* out: input samples currently buffered inside stream encoder */
};

/* Error codes */
enum {
    TA_OK                     = 0,
    TA_ERR_UNKNOWN            = -1,
    TA_ERR_INVALID_PARAM      = -2,
    TA_ERR_INVALID_HANDLE     = -3,
    TA_ERR_INIT_FAILED        = -4,
    TA_ERR_ENCODE_FAILED      = -5,
    TA_ERR_DECODE_FAILED      = -6,
    TA_ERR_BUFFER_TOO_SMALL   = -7,
    TA_ERR_NOT_SUPPORTED      = -8,
    TA_ERR_BAD_STATE          = -9,
    TA_ERR_OUT_OF_MEMORY      = -10
};

typedef void* TelaHandle;

/* Library metadata & capability introspection */
TA_API int ta_abi_version(void);
TA_API const char* ta_version(void);
TA_API int ta_has_codec(int codec_type, int direction);
TA_API int ta_has_resample_backend(int backend);
TA_API const char* ta_error_string(int error_code);

/* Handle lifecycle: create -> set_int -> open -> encode/decode -> destroy */
TA_API int ta_create(int codec_type, int direction, TelaHandle* out_handle);
TA_API int ta_set_int(TelaHandle handle, int param_id, int value);
TA_API int ta_get_int(TelaHandle handle, int param_id, int* value);
TA_API int ta_set_data(TelaHandle handle, int param_id, const uint8_t* data, int size);
TA_API int ta_get_data(TelaHandle handle, int param_id, uint8_t* data, int* size);
TA_API int ta_open(TelaHandle handle);
TA_API int ta_reset(TelaHandle handle);
TA_API int ta_destroy(TelaHandle handle);
TA_API const char* ta_last_error(TelaHandle handle);

/*
 * PCM length convention for ALL ta_* functions:
 * sample counts are total int16 values (frames * channels), NOT bytes and NOT per-channel frames.
 */

/* Packet codecs (Opus, Speex, WAV pass-through). Opus data==NULL/size==0 runs PLC filling up to out_capacity/2/channels samples/ch. */
TA_API int ta_encode_packet(TelaHandle handle, const int16_t* pcm, int in_samples,
                            uint8_t* out, int out_capacity, int* out_bytes);
TA_API int ta_decode_packet(TelaHandle handle, const uint8_t* data, int size,
                            int16_t* out_pcm, int out_capacity, int* out_samples);
/* Opus FEC decode (speex returns TA_ERR_NOT_SUPPORTED). */
TA_API int ta_decode_fec(TelaHandle handle, const uint8_t* data, int size,
                         int16_t* out_pcm, int out_capacity, int* out_samples);

/* Stream MP3 encode (libmp3lame). Use ta_encode_bound to size output buffer safely. */
TA_API int ta_encode_bound(TelaHandle handle, int in_samples);
TA_API int ta_encode_stream(TelaHandle handle, const int16_t* pcm, int in_samples,
                            uint8_t* out, int out_capacity, int* out_bytes);
TA_API int ta_flush_encoder(TelaHandle handle, uint8_t* out, int out_capacity, int* out_bytes);

/*
 * Stream MP3 decode (minimp3). Feed arbitrary compressed byte chunks; decoded PCM goes into
 * an internal FIFO and is drained into out_pcm up to out_capacity without losing remainder.
 * Check TA_PARAM_PCM_AVAILABLE to see how much PCM is still buffered after a call.
 */
TA_API int ta_decode_stream(TelaHandle handle, const uint8_t* data, int size,
                            int16_t* out_pcm, int out_capacity, int* out_samples);
TA_API int ta_read_pcm(TelaHandle handle, int16_t* out_pcm, int out_capacity, int* out_samples);

/* SpeexDSP PCM preprocessing (TA_CODEC_PREPROCESS): denoise / AGC / dereverb / VAD on PCM. */
TA_API int ta_process_pcm(TelaHandle handle, const int16_t* in_pcm, int in_samples,
                          int16_t* out_pcm, int out_capacity, int* out_samples);

/* Resampler (libsoxr / SpeexDSP). in_pcm==NULL or in_samples==0 with in_eof!=0 flushes filter tail. */
TA_API int ta_resampler_create(int in_rate, int out_rate, int channels,
                               int backend, int quality, TelaHandle* out_handle);
TA_API int ta_resampler_process(TelaHandle handle, const int16_t* in_pcm, int in_samples,
                                int16_t* out_pcm, int out_capacity, int* out_samples);
TA_API int ta_resampler_flush(TelaHandle handle, int16_t* out_pcm, int out_capacity, int* out_samples);
TA_API int ta_resampler_reset(TelaHandle handle);
TA_API int ta_resampler_destroy(TelaHandle handle);
TA_API const char* ta_resampler_last_error(TelaHandle handle);

/* WAV RIFF 44-byte PCM header generator / encapsulation helper (compatible with audio-codec-api). */
TA_API int ta_wav_header(int sample_rate, int channels, int data_bytes, uint8_t* out, int out_capacity);
TA_API int ta_encapsulate(int codec_type, int sample_rate, int channels,
                          const uint8_t* in_data, int in_size,
                          uint8_t* out_buffer, int out_capacity, int* out_size);

#ifdef __cplusplus
}
#endif

#endif /* TELA_AUDIO_H */
