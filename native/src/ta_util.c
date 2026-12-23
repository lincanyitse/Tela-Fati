#include "ta_internal.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void* ta_realloc_grow(void* ptr, size_t* cap, size_t elem_size, size_t needed) {
    size_t new_cap = (*cap > 0) ? *cap : 1024;
    while (new_cap < needed) {
        new_cap *= 2;
    }
    void* next = realloc(ptr, new_cap * elem_size);
    if (!next) return NULL;
    *cap = new_cap;
    return next;
}

int ta_sfifo_push(TaShortFifo* f, const int16_t* src, size_t n) {
    if (n == 0) return TA_OK;
    if (!src) return TA_ERR_INVALID_PARAM;
    if (f->head > 0 && f->head + f->size + n > f->cap) {
        memmove(f->data, f->data + f->head, f->size * sizeof(int16_t));
        f->head = 0;
    }
    if (f->head + f->size + n > f->cap) {
        int16_t* next = (int16_t*)ta_realloc_grow(f->data, &f->cap, sizeof(int16_t), f->head + f->size + n);
        if (!next) return TA_ERR_OUT_OF_MEMORY;
        f->data = next;
    }
    memcpy(f->data + f->head + f->size, src, n * sizeof(int16_t));
    f->size += n;
    return TA_OK;
}

int ta_sfifo_pop(TaShortFifo* f, int16_t* dst, int max_n) {
    if (max_n <= 0) return 0;
    size_t n = (size_t)max_n < f->size ? (size_t)max_n : f->size;
    if (n > 0) {
        if (dst) memcpy(dst, f->data + f->head, n * sizeof(int16_t));
        f->head += n;
        f->size -= n;
        if (f->size == 0) f->head = 0;
    }
    return (int)n;
}

void ta_sfifo_clear(TaShortFifo* f) {
    f->head = 0;
    f->size = 0;
}

void ta_sfifo_free(TaShortFifo* f) {
    free(f->data);
    f->data = NULL;
    f->head = 0;
    f->size = 0;
    f->cap = 0;
}

int ta_bfifo_push(TaByteFifo* f, const uint8_t* src, size_t n) {
    if (n == 0) return TA_OK;
    if (!src) return TA_ERR_INVALID_PARAM;
    if (f->head > 0 && f->head + f->size + n > f->cap) {
        memmove(f->data, f->data + f->head, f->size);
        f->head = 0;
    }
    if (f->head + f->size + n > f->cap) {
        uint8_t* next = (uint8_t*)ta_realloc_grow(f->data, &f->cap, sizeof(uint8_t), f->head + f->size + n);
        if (!next) return TA_ERR_OUT_OF_MEMORY;
        f->data = next;
    }
    memcpy(f->data + f->head + f->size, src, n);
    f->size += n;
    return TA_OK;
}

void ta_bfifo_consume(TaByteFifo* f, size_t n) {
    if (n > f->size) n = f->size;
    f->head += n;
    f->size -= n;
    if (f->size == 0) f->head = 0;
}

void ta_bfifo_clear(TaByteFifo* f) {
    f->head = 0;
    f->size = 0;
}

void ta_bfifo_free(TaByteFifo* f) {
    free(f->data);
    f->data = NULL;
    f->head = 0;
    f->size = 0;
    f->cap = 0;
}

int ta_fail(TaContext* ctx, int code, const char* fmt, ...) {
    char* buf = NULL;
    size_t cap = 0;
    if (ctx) {
        buf = ctx->last_error;
        cap = sizeof(ctx->last_error);
    } else {
#ifdef _MSC_VER
#define TA_TLS __declspec(thread)
#elif defined(__GNUC__) || defined(__clang__)
#define TA_TLS __thread
#else
#define TA_TLS _Thread_local
#endif
        static TA_TLS char fallback[512];
        buf = fallback;
        cap = sizeof(fallback);
    }
    if (buf && cap > 0) {
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(buf, cap, fmt ? fmt : "error", ap);
        va_end(ap);
        buf[cap - 1] = '\0';
    }
    return code;
}

TaContext* ta_ctx(TelaHandle h) {
    TaContext* ctx = (TaContext*)h;
    if (!ctx || ctx->magic != TA_CODEC_MAGIC) return NULL;
    return ctx;
}
