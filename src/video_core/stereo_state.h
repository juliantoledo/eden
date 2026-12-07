// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <atomic>
#include "common/common_types.h"

namespace VideoCore {

struct StereoParamsSnapshot {
    bool enabled{false};
    f32 separation{0.03f};
    f32 convergence{1.0f};
    f32 hud_popout{0.0f};
    bool swap_eyes{false};
};

class StereoState {
public:
    static StereoState& Instance() noexcept {
        static StereoState instance;
        return instance;
    }

    void SetConfig(bool enabled_, f32 separation_, f32 convergence_, f32 hud_popout_,
                   bool swap_eyes_) noexcept {
        separation.store(separation_, std::memory_order_relaxed);
        convergence.store(convergence_, std::memory_order_relaxed);
        hud_popout.store(hud_popout_, std::memory_order_relaxed);
        swap_eyes.store(swap_eyes_, std::memory_order_relaxed);
        enabled.store(enabled_, std::memory_order_release);
    }

    [[nodiscard]] bool IsEnabled() const noexcept {
        return enabled.load(std::memory_order_acquire);
    }

    [[nodiscard]] StereoParamsSnapshot Snapshot() const noexcept {
        const bool is_enabled = enabled.load(std::memory_order_acquire);
        return StereoParamsSnapshot{
            .enabled = is_enabled,
            .separation = separation.load(std::memory_order_relaxed),
            .convergence = convergence.load(std::memory_order_relaxed),
            .hud_popout = hud_popout.load(std::memory_order_relaxed),
            .swap_eyes = swap_eyes.load(std::memory_order_relaxed),
        };
    }

private:
    std::atomic<bool> enabled{false};
    std::atomic<f32> separation{0.03f};
    std::atomic<f32> convergence{1.0f};
    std::atomic<f32> hud_popout{0.0f};
    std::atomic<bool> swap_eyes{false};
};

} // namespace VideoCore
