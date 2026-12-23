#include "rawframe_core.h"
#include "shift_dynamic_merge.h"

#include <stdint.h>

namespace {

inline bool is_aligned_16(const void* p) {
    return (reinterpret_cast<uintptr_t>(p) & 15u) == 0u;
}

constexpr bool supported_count(int32_t n) {
    return n == 16 || n == 32 || n == 48 || n == 64;
}

rf_status_t validate_frame_desc(const rf_frame_desc_t* desc) {
    if (!desc || !desc->samples || !desc->calibration_19) {
        return RF_ERR_INVALID_ARG;
    }
    if (!shift_dynamic::dimensions(desc->width, desc->height)) {
        return RF_ERR_UNSUPPORTED_DIMENSIONS;
    }
    if (desc->cfa < RF_CFA_RGGB || desc->cfa > RF_CFA_BGGR) {
        return RF_ERR_INVALID_CFA;
    }
    const int32_t packed_stride = desc->width * 2;
    if (desc->row_stride_bytes != 0 && desc->row_stride_bytes != packed_stride) {
        return RF_ERR_UNSUPPORTED_STRIDE;
    }
    return RF_OK;
}

}  // namespace

extern "C" {

const char* rf_core_version_string(void) {
    return "rawframe-core-1.0.0";
}

const char* rf_status_message(rf_status_t status) {
    switch (status) {
        case RF_OK: return "ok";
        case RF_ERR_INVALID_ARG: return "invalid argument";
        case RF_ERR_UNSUPPORTED_DIMENSIONS: return "unsupported image dimensions";
        case RF_ERR_UNSUPPORTED_COUNT: return "unsupported frame count (expected 16, 32, 48, or 64)";
        case RF_ERR_INVALID_CFA: return "invalid Bayer CFA pattern";
        case RF_ERR_MISALIGNED_BUFFER: return "workspace buffer must be 16-byte aligned and sufficiently sized";
        case RF_ERR_UNSUPPORTED_STRIDE: return "v1 core requires tightly packed uint16 Bayer rows";
        case RF_ERR_ALIGNMENT_FAILED: return "frame alignment did not meet quality threshold";
        case RF_ERR_MERGE_FAILED: return "multi-frame stripe merge failed";
        default: return "unknown status";
    }
}

int32_t rf_core_dimensions_valid(int32_t width, int32_t height) {
    return shift_dynamic::dimensions(width, height) ? 1 : 0;
}

int32_t rf_core_count_valid(int32_t frame_count) {
    return supported_count(frame_count) ? 1 : 0;
}

size_t rf_core_buffer_bytes(rf_buffer_kind_t kind, int32_t width, int32_t height, int32_t frame_count) {
    if (!shift_dynamic::dimensions(width, height) || !supported_count(frame_count)) {
        return 0;
    }
    switch (kind) {
        case RF_BUF_GRIDS:
            return static_cast<size_t>(frame_count) * shift_dynamic::gridBytes(width, height);
        case RF_BUF_ALIGN_SCRATCH:
            return static_cast<size_t>(shift_dynamic::scratchBytes(width, height));
        case RF_BUF_MERGE_SCRATCH:
            return static_cast<size_t>(shift::MERGE_BYTES);
        default:
            return 0;
    }
}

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
) {
    if (out_stats) {
        *out_stats = rf_align_stats_t{0.0f, 0.0f, 0.0f, 1.0f, 0, 0};
    }
    rf_status_t st = validate_frame_desc(reference_desc);
    if (st != RF_OK) return st;
    st = validate_frame_desc(frame_desc);
    if (st != RF_OK) return st;

    if (reference_desc->width != frame_desc->width ||
        reference_desc->height != frame_desc->height ||
        reference_desc->cfa != frame_desc->cfa) {
        return RF_ERR_INVALID_ARG;
    }
    if (!supported_count(frame_count)) {
        return RF_ERR_UNSUPPORTED_COUNT;
    }
    if (slot < 1 || slot >= frame_count || !grids_buf || !scratch_buf) {
        return RF_ERR_INVALID_ARG;
    }
    const size_t need_grids = rf_core_buffer_bytes(RF_BUF_GRIDS, reference_desc->width, reference_desc->height, frame_count);
    const size_t need_scratch = rf_core_buffer_bytes(RF_BUF_ALIGN_SCRATCH, reference_desc->width, reference_desc->height, frame_count);
    if (!is_aligned_16(grids_buf) || !is_aligned_16(scratch_buf) ||
        grids_buf_bytes < need_grids || scratch_buf_bytes < need_scratch) {
        return RF_ERR_MISALIGNED_BUFFER;
    }

    shift_dynamic::Grid& grid = shift_dynamic::gridAt(grids_buf, slot, reference_desc->width, reference_desc->height);
    const bool hdr = (frame_count == 48);
    const bool ok = shift_dynamic::align(
        reference_desc->samples,
        frame_desc->samples,
        reference_desc->width,
        reference_desc->height,
        reference_desc->cfa,
        scratch_buf,
        grid,
        reference_desc->calibration_19,
        frame_desc->calibration_19,
        hdr,
        optional_seed_6
    );
    if (!ok || !grid.valid) {
        grid.valid = 0;
        return RF_ERR_ALIGNMENT_FAILED;
    }
    if (out_stats) {
        out_stats->dx = grid.dx;
        out_stats->dy = grid.dy;
        out_stats->confidence = grid.confidence;
        out_stats->gain = grid.gain;
        out_stats->inliers = grid.inliers;
        out_stats->valid = grid.valid;
    }
    return RF_OK;
}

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
) {
    if (out_supported_pixels) *out_supported_pixels = 0;
    if (!shift_dynamic::dimensions(width, height)) return RF_ERR_UNSUPPORTED_DIMENSIONS;
    if (!supported_count(frame_count)) return RF_ERR_UNSUPPORTED_COUNT;
    if (cfa < RF_CFA_RGGB || cfa > RF_CFA_BGGR) return RF_ERR_INVALID_CFA;
    if (!frames || !grids_buf || !metadata_flat || !scratch_buf || !out_rgb16) {
        return RF_ERR_INVALID_ARG;
    }
    if (y0 < 0 || rows < 1 || rows > 64 || y0 > height - rows || (y0 & 1) || (rows & 1)) {
        return RF_ERR_INVALID_ARG;
    }
    if (extra_stops < 0 || extra_stops > 2 || (extra_stops != 0 && frame_count != 48)) {
        return RF_ERR_INVALID_ARG;
    }
    for (int32_t i = 0; i < frame_count; ++i) {
        if (!frames[i]) return RF_ERR_INVALID_ARG;
    }
    const size_t need_grids = rf_core_buffer_bytes(RF_BUF_GRIDS, width, height, frame_count);
    const size_t need_scratch = rf_core_buffer_bytes(RF_BUF_MERGE_SCRATCH, width, height, frame_count);
    const size_t need_rgb = static_cast<size_t>(24LL * width * rows);
    if (!is_aligned_16(grids_buf) || !is_aligned_16(scratch_buf) ||
        grids_buf_bytes < need_grids || scratch_buf_bytes < need_scratch || out_rgb16_bytes < need_rgb) {
        return RF_ERR_MISALIGNED_BUFFER;
    }

    int supported = 0;
    const bool ok = shift_dynamic::merge(
        frames,
        grids_buf,
        metadata_flat,
        cfa,
        y0,
        rows,
        scratch_buf,
        &supported,
        frame_count,
        frame_count == 48,
        out_rgb16,
        extra_stops,
        width,
        height
    );
    if (!ok) {
        return RF_ERR_MERGE_FAILED;
    }
    if (out_supported_pixels) {
        *out_supported_pixels = static_cast<int32_t>(supported);
    }
    return RF_OK;
}

}  // extern "C"
