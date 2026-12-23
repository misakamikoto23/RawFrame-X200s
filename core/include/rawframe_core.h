#ifndef RAWFRAME_CORE_H
#define RAWFRAME_CORE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * RawFrame Shared Image Core — Stable C ABI (v1.0.0)
 *
 * Platform-neutral boundary intended for Android JNI wrappers, future iOS Swift
 * bridging headers, and desktop benchmark/regression tools.
 * Contains zero Android/JNI or Apple/AVFoundation dependencies.
 */

#define RF_CORE_ABI_MAJOR 1
#define RF_CORE_ABI_MINOR 0
#define RF_CORE_ABI_PATCH 0

typedef enum rf_status_t {
    RF_OK = 0,
    RF_ERR_INVALID_ARG = 1,
    RF_ERR_UNSUPPORTED_DIMENSIONS = 2,
    RF_ERR_UNSUPPORTED_COUNT = 3,
    RF_ERR_INVALID_CFA = 4,
    RF_ERR_MISALIGNED_BUFFER = 5,
    RF_ERR_UNSUPPORTED_STRIDE = 6,
    RF_ERR_ALIGNMENT_FAILED = 7,
    RF_ERR_MERGE_FAILED = 8
} rf_status_t;

typedef enum rf_cfa_t {
    RF_CFA_RGGB = 0,
    RF_CFA_GRBG = 1,
    RF_CFA_GBRG = 2,
    RF_CFA_BGGR = 3
} rf_cfa_t;

typedef enum rf_buffer_kind_t {
    RF_BUF_GRIDS = 0,
    RF_BUF_ALIGN_SCRATCH = 1,
    RF_BUF_MERGE_SCRATCH = 2
} rf_buffer_kind_t;

/**
 * Platform-normalized Bayer RAW frame descriptor.
 * Current v1 implementation requires tightly packed uint16_t Bayer planes
 * (row_stride_bytes == 0 or row_stride_bytes == width * 2).
 */
typedef struct rf_frame_desc_t {
    int32_t width;
    int32_t height;
    int32_t row_stride_bytes;
    int32_t effective_bits;
    int32_t cfa;
    const uint16_t* samples;
    const float* calibration_19; /**< [black0..3, white, wb0..3, ccm0..8, relExposure] */
} rf_frame_desc_t;

typedef struct rf_align_stats_t {
    float dx;
    float dy;
    float confidence;
    float gain;
    int32_t inliers;
    int32_t valid;
} rf_align_stats_t;

/** Returns semantic version string for the shared C++ core algorithm/ABI. */
const char* rf_core_version_string(void);

/** Returns a human-readable ASCII description of a status code. */
const char* rf_status_message(rf_status_t status);

/** Returns 1 if (width, height) is accepted by the dynamic MFSR engine, else 0. */
int32_t rf_core_dimensions_valid(int32_t width, int32_t height);

/** Returns 1 if frame_count is supported (16, 32, 48, 64), else 0. */
int32_t rf_core_count_valid(int32_t frame_count);

/**
 * Returns exact caller-allocated byte size for 16-byte-aligned workspaces.
 * Returns 0 on invalid arguments.
 */
size_t rf_core_buffer_bytes(rf_buffer_kind_t kind, int32_t width, int32_t height, int32_t frame_count);

/**
 * Aligns frame_desc[slot] against reference_desc and writes local motion grid
 * into 16-byte-aligned grids_buf[slot].
 *
 * optional_seed_6: optional [dx, dy, xx, xy, yx, yy] affine seed, or NULL.
 */
rf_status_t rf_core_align_frame(
    const rf_frame_desc_t* reference_desc,
    const rf_frame_desc_t* frame_desc,
    int32_t frame_count,
    int32_t slot,
    void* grids_buf,
    size_t grids_buf_bytes,
    void* scratch_buf,
    size_t scratch_buf_bytes,
    const float* optional_seed_6,
    rf_align_stats_t* out_stats
);

/**
 * Fuses a horizontal stripe [y0, y0 + rows) of input Bayer frames into 2x
 * linear RGB16 output (24 * width * rows bytes = 3 * uint16_t per 2x output pixel).
 *
 * frames: array of frame_count tightly packed uint16_t Bayer pointers (ref first).
 * metadata_flat: 19 * frame_count floats in reference-first order.
 */
rf_status_t rf_core_merge_stripe(
    const uint16_t* const* frames,
    const void* grids_buf,
    size_t grids_buf_bytes,
    const float* metadata_flat,
    int32_t frame_count,
    int32_t width,
    int32_t height,
    int32_t cfa,
    int32_t y0,
    int32_t rows,
    int32_t extra_stops,
    void* scratch_buf,
    size_t scratch_buf_bytes,
    uint16_t* out_rgb16,
    size_t out_rgb16_bytes,
    int32_t* out_supported_pixels
);

#ifdef __cplusplus
}
#endif

#endif /* RAWFRAME_CORE_H */
