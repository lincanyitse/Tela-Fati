#include "../ta_internal.h"

#include <speex/speex_preprocess.h>

#include <stdlib.h>
#include <string.h>

typedef struct {
    SpeexPreprocessState* st;
    TaShortFifo in_fifo;
    TaShortFifo out_fifo;
    int16_t* scratch;
    int frame_size;
    int last_vad;
} PrePriv;

static void pre_apply_ctls(PrePriv* p, TaContext* ctx) {
    if (!p || !p->st) return;
    int v = ctx->denoise ? 1 : 0;
    speex_preprocess_ctl(p->st, SPEEX_PREPROCESS_SET_DENOISE, &v);
    v = ctx->agc ? 1 : 0;
    speex_preprocess_ctl(p->st, SPEEX_PREPROCESS_SET_AGC, &v);
    v = ctx->dereverb ? 1 : 0;
    speex_preprocess_ctl(p->st, SPEEX_PREPROCESS_SET_DEREVERB, &v);
    v = ctx->vad ? 1 : 0;
    speex_preprocess_ctl(p->st, SPEEX_PREPROCESS_SET_VAD, &v);
}

static int pre_open(TaContext* ctx) {
    PrePriv* p = (PrePriv*)ctx->private_data;
    if (ctx->channels != 1) {
        return ta_fail(ctx, TA_ERR_NOT_SUPPORTED, "PREPROCESS expects mono PCM (channels=1)");
    }
    int fs = ctx->frame_size_samples > 0
            ? ctx->frame_size_samples
            : (ctx->sample_rate * ctx->frame_duration_ms) / 1000;
    if (fs <= 0) fs = ctx->sample_rate * 20 / 1000;
    p->frame_size = fs;
    p->st = speex_preprocess_state_init(fs, ctx->sample_rate);
    if (!p->st) return ta_fail(ctx, TA_ERR_INIT_FAILED, "speex_preprocess_state_init failed");
    p->scratch = (int16_t*)malloc((size_t)fs * sizeof(int16_t));
    if (!p->scratch) return ta_fail(ctx, TA_ERR_OUT_OF_MEMORY, "out of memory");
    ctx->frame_size_samples = fs;
    pre_apply_ctls(p, ctx);
    return TA_OK;
}

static int pre_reset(TaContext* ctx) {
    PrePriv* p = (PrePriv*)ctx->private_data;
    ta_sfifo_clear(&p->in_fifo);
    ta_sfifo_clear(&p->out_fifo);
    p->last_vad = 0;
    return TA_OK;
}

static void pre_destroy(TaContext* ctx) {
    PrePriv* p = (PrePriv*)ctx->private_data;
    if (!p) return;
    if (p->st) speex_preprocess_state_destroy(p->st);
    ta_sfifo_free(&p->in_fifo);
    ta_sfifo_free(&p->out_fifo);
    free(p->scratch);
    free(p);
    ctx->private_data = NULL;
}

static int pre_process(TaContext* ctx, const int16_t* in_pcm, int in_samples,
                       int16_t* out_pcm, int out_cap, int* out_samples) {
    PrePriv* p = (PrePriv*)ctx->private_data;
    *out_samples = 0;
    if (out_cap < 0) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "negative out_capacity");
    int r = ta_sfifo_push(&p->in_fifo, in_pcm, (size_t)in_samples);
    if (r != TA_OK) return ta_fail(ctx, r, "failed to buffer PCM input");

    int fs = p->frame_size;
    while ((int)p->in_fifo.size >= fs) {
        ta_sfifo_pop(&p->in_fifo, p->scratch, fs);
        p->last_vad = speex_preprocess_run(p->st, (spx_int16_t*)p->scratch);
        r = ta_sfifo_push(&p->out_fifo, p->scratch, (size_t)fs);
        if (r != TA_OK) return ta_fail(ctx, r, "out of memory in preprocess FIFO");
    }
    if (out_pcm && out_cap > 0) {
        *out_samples = ta_sfifo_pop(&p->out_fifo, out_pcm, out_cap);
    }
    return TA_OK;
}

static int pre_read_pcm(TaContext* ctx, int16_t* out_pcm, int out_cap, int* out_samples) {
    PrePriv* p = (PrePriv*)ctx->private_data;
    *out_samples = 0;
    if (!out_pcm || out_cap <= 0) return ta_fail(ctx, TA_ERR_INVALID_PARAM, "invalid PCM buffer");
    *out_samples = ta_sfifo_pop(&p->out_fifo, out_pcm, out_cap);
    return TA_OK;
}

static int pre_set_param(TaContext* ctx, int param_id, int value) {
    (void)value;
    PrePriv* p = (PrePriv*)ctx->private_data;
    if (p && p->st) {
        switch (param_id) {
            case TA_PARAM_DENOISE:
            case TA_PARAM_AGC:
            case TA_PARAM_DEREVERB:
            case TA_PARAM_VAD:
                pre_apply_ctls(p, ctx);
                break;
            default: break;
        }
    }
    return TA_OK;
}

static int pre_get_param(TaContext* ctx, int param_id, int* value) {
    PrePriv* p = (PrePriv*)ctx->private_data;
    if (param_id == TA_PARAM_VAD && p) { *value = p->last_vad; return TA_OK; }
    if (param_id == TA_PARAM_PCM_AVAILABLE && p) { *value = (int)p->out_fifo.size; return TA_OK; }
    return TA_ERR_INVALID_PARAM;
}

int create_preprocess_context(TaContext* ctx) {
    PrePriv* p = (PrePriv*)calloc(1, sizeof(PrePriv));
    if (!p) return TA_ERR_OUT_OF_MEMORY;
    ctx->private_data = p;
    ctx->open = pre_open;
    ctx->reset = pre_reset;
    ctx->destroy_private = pre_destroy;
    ctx->process_pcm = pre_process;
    ctx->read_pcm = pre_read_pcm;
    ctx->set_param = pre_set_param;
    ctx->get_param = pre_get_param;
    return TA_OK;
}
