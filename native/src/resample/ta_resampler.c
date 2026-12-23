#include "../ta_internal.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef TA_WITH_SOXR
#include <soxr.h>
#endif

#ifdef TA_WITH_SPEEXDSP
#include <speex/speex_resampler.h>
#endif

#define RS_SCRATCH_FRAMES 4096

typedef struct {
    uint32_t magic;
    int in_rate;
    int out_rate;
    int channels;
    int backend;
    int eof_reached;
    char last_error[512];
    TaShortFifo out_ready;
#ifdef TA_WITH_SOXR
    soxr_t soxr;
#endif
#ifdef TA_WITH_SPEEXDSP
    SpeexResamplerState* spx;
#endif
} TaResampler;

static TaResampler* rs_handle(TelaHandle h) {
    TaResampler* r = (TaResampler*)h;
    if (!r || r->magic != TA_RESAMP_MAGIC) return NULL;
    return r;
}

static int rs_fail(TaResampler* r, int code, const char* fmt, ...) {
    if (r) {
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(r->last_error, sizeof(r->last_error), fmt ? fmt : "error", ap);
        va_end(ap);
        r->last_error[sizeof(r->last_error) - 1] = '\0';
    }
    return code;
}

TA_API const char* ta_resampler_last_error(TelaHandle handle) {
    TaResampler* r = rs_handle(handle);
    if (!r) return "invalid resampler handle";
    return r->last_error[0] ? r->last_error : NULL;
}

static void rs_pop_out(TaResampler* r, int16_t* out_pcm, int out_cap, int* out_samples) {
    *out_samples = (out_pcm && out_cap > 0) ? ta_sfifo_pop(&r->out_ready, out_pcm, (size_t)out_cap) : 0;
}

TA_API int ta_resampler_create(int in_rate, int out_rate, int channels,
                               int backend, int quality, TelaHandle* out_handle) {
    if (!out_handle) return TA_ERR_INVALID_PARAM;
    *out_handle = NULL;
    if (in_rate <= 0 || out_rate <= 0 || (channels != 1 && channels != 2)) {
        return TA_ERR_INVALID_PARAM;
    }

    if (backend == TA_RESAMPLE_AUTO) {
#ifdef TA_WITH_SOXR
        backend = TA_RESAMPLE_SOXR;
#else
        backend = TA_RESAMPLE_SPEEXDSP;
#endif
    }
    if (!ta_has_resample_backend(backend)) return TA_ERR_NOT_SUPPORTED;

    TaResampler* r = (TaResampler*)calloc(1, sizeof(TaResampler));
    if (!r) return TA_ERR_OUT_OF_MEMORY;
    r->magic = TA_RESAMP_MAGIC;
    r->in_rate = in_rate;
    r->out_rate = out_rate;
    r->channels = channels;
    r->backend = backend;

    if (backend == TA_RESAMPLE_SOXR) {
#ifdef TA_WITH_SOXR
        unsigned recipe = SOXR_HQ;
        switch (quality) {
            case 0: recipe = SOXR_QQ; break;
            case 1: recipe = SOXR_LQ; break;
            case 2: recipe = SOXR_MQ; break;
            case 3: recipe = SOXR_HQ; break;
            case 4: recipe = SOXR_VHQ; break;
            default: recipe = SOXR_HQ; break;
        }
        soxr_io_spec_t io = soxr_io_spec(SOXR_INT16_I, SOXR_INT16_I);
        io.flags = SOXR_NO_DITHER;
        soxr_quality_spec_t qs = soxr_quality_spec(recipe, 0);
        soxr_runtime_spec_t rs = soxr_runtime_spec(1);
        soxr_error_t err = NULL;
        r->soxr = soxr_create((double)in_rate, (double)out_rate, (unsigned)channels, &err, &io, &qs, &rs);
        if (!r->soxr || err) {
            rs_fail(r, TA_ERR_INIT_FAILED, "soxr_create failed: %s", err ? err : "unknown");
            free(r);
            return TA_ERR_INIT_FAILED;
        }
#endif
    } else {
#ifdef TA_WITH_SPEEXDSP
        int q = (quality >= 0 && quality <= 10) ? quality : 4;
        int err = 0;
        r->spx = speex_resampler_init(channels, (spx_uint32_t)in_rate, (spx_uint32_t)out_rate, q, &err);
        if (!r->spx || err != RESAMPLER_ERR_SUCCESS) {
            rs_fail(r, TA_ERR_INIT_FAILED, "speex_resampler_init failed: err=%d", err);
            free(r);
            return TA_ERR_INIT_FAILED;
        }
#endif
    }

    *out_handle = (TelaHandle)r;
    return TA_OK;
}

static int rs_push_scratch(TaResampler* r, const int16_t* scratch, size_t frames) {
    if (frames == 0) return TA_OK;
    size_t n = frames * (size_t)r->channels;
    return ta_sfifo_push(&r->out_ready, scratch, n);
}

TA_API int ta_resampler_process(TelaHandle handle, const int16_t* in_pcm, int in_samples,
                                int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaResampler* r = rs_handle(handle);
    if (!r || !out_samples) return TA_ERR_INVALID_HANDLE;
    *out_samples = 0;
    if (in_samples < 0 || in_samples % r->channels != 0) {
        return rs_fail(r, TA_ERR_INVALID_PARAM, "in_samples (%d) must be non-negative multiple of channels (%d)", in_samples, r->channels);
    }
    if (in_samples > 0 && !in_pcm) return rs_fail(r, TA_ERR_INVALID_PARAM, "in_pcm is NULL");

    int16_t scratch[RS_SCRATCH_FRAMES * 2];
    const int16_t* src = in_pcm;
    size_t rem_frames = (size_t)(in_samples / r->channels);

    if (r->backend == TA_RESAMPLE_SOXR) {
#ifdef TA_WITH_SOXR
        while (rem_frames > 0) {
            size_t want = rem_frames > RS_SCRATCH_FRAMES ? RS_SCRATCH_FRAMES : rem_frames;
            size_t idone = 0, odone = 0;
            soxr_error_t err = soxr_process(r->soxr, src, want, &idone, scratch, RS_SCRATCH_FRAMES, &odone);
            if (err) return rs_fail(r, TA_ERR_UNKNOWN, "soxr_process error: %s", err);
            int pr = rs_push_scratch(r, scratch, odone);
            if (pr != TA_OK) return rs_fail(r, pr, "out of memory in resampler FIFO");
            src += idone * (size_t)r->channels;
            rem_frames -= idone;
            if (idone == 0 && odone == 0) break;
        }
#endif
    } else {
#ifdef TA_WITH_SPEEXDSP
        while (rem_frames > 0) {
            spx_uint32_t ilen = (spx_uint32_t)(rem_frames > RS_SCRATCH_FRAMES ? RS_SCRATCH_FRAMES : rem_frames);
            spx_uint32_t olen = (spx_uint32_t)(RS_SCRATCH_FRAMES * 2 / r->channels);
            int err = speex_resampler_process_interleaved_int(r->spx, (const spx_int16_t*)src, &ilen, (spx_int16_t*)scratch, &olen);
            if (err != RESAMPLER_ERR_SUCCESS) return rs_fail(r, TA_ERR_UNKNOWN, "speex_resampler error: %d", err);
            int pr = rs_push_scratch(r, scratch, olen);
            if (pr != TA_OK) return rs_fail(r, pr, "out of memory in resampler FIFO");
            src += (size_t)ilen * (size_t)r->channels;
            rem_frames -= ilen;
            if (ilen == 0 && olen == 0) break;
        }
#endif
    }

    rs_pop_out(r, out_pcm, out_capacity, out_samples);
    return TA_OK;
}

TA_API int ta_resampler_flush(TelaHandle handle, int16_t* out_pcm, int out_capacity, int* out_samples) {
    TaResampler* r = rs_handle(handle);
    if (!r || !out_samples) return TA_ERR_INVALID_HANDLE;
    *out_samples = 0;

    int16_t scratch[RS_SCRATCH_FRAMES * 2];
    if (!r->eof_reached) {
        if (r->backend == TA_RESAMPLE_SOXR) {
#ifdef TA_WITH_SOXR
            for (;;) {
                size_t idone = 0, odone = 0;
                soxr_error_t err = soxr_process(r->soxr, NULL, 0, &idone, scratch, RS_SCRATCH_FRAMES, &odone);
                if (err) return rs_fail(r, TA_ERR_UNKNOWN, "soxr flush error: %s", err);
                int pr = rs_push_scratch(r, scratch, odone);
                if (pr != TA_OK) return rs_fail(r, pr, "out of memory in resampler FIFO");
                if (odone == 0) { r->eof_reached = 1; break; }
            }
#endif
        } else {
            r->eof_reached = 1;
        }
    }
    rs_pop_out(r, out_pcm, out_capacity, out_samples);
    return TA_OK;
}

TA_API int ta_resampler_reset(TelaHandle handle) {
    TaResampler* r = rs_handle(handle);
    if (!r) return TA_ERR_INVALID_HANDLE;
    ta_sfifo_clear(&r->out_ready);
    r->eof_reached = 0;
    if (r->backend == TA_RESAMPLE_SOXR) {
#ifdef TA_WITH_SOXR
        soxr_error_t err = soxr_clear(r->soxr);
        if (err) return rs_fail(r, TA_ERR_UNKNOWN, "soxr_clear failed: %s", err);
#endif
    } else {
#ifdef TA_WITH_SPEEXDSP
        speex_resampler_reset_mem(r->spx);
#endif
    }
    return TA_OK;
}

TA_API int ta_resampler_destroy(TelaHandle handle) {
    TaResampler* r = (TaResampler*)handle;
    if (!r) return TA_OK;
    if (r->magic != TA_RESAMP_MAGIC) return TA_ERR_INVALID_HANDLE;
    if (r->backend == TA_RESAMPLE_SOXR) {
#ifdef TA_WITH_SOXR
        if (r->soxr) soxr_delete(r->soxr);
#endif
    } else {
#ifdef TA_WITH_SPEEXDSP
        if (r->spx) speex_resampler_destroy(r->spx);
#endif
    }
    ta_sfifo_free(&r->out_ready);
    r->magic = 0;
    free(r);
    return TA_OK;
}
