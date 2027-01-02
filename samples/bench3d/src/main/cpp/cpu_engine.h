#pragma once

#include <atomic>
#include <cstdint>
#include <string>

namespace bench3d {

enum class CpuTestId : int {
    CPU_SINGLE = 0,
    CPU_MULTI = 1,
    MEM_BANDWIDTH = 2,
    CONTAINER_TAX = 3,
};

struct CpuResult {
    bool ok = false;
    std::string error;
    std::string test_id;
    int threads = 1;
    double elapsed_s = 0.0;
    double primary_value = 0.0;
    std::string primary_unit;
    double secondary_value = 0.0;
    std::string secondary_unit;
    double tertiary_value = 0.0;
    std::string tertiary_unit;
    int score = 0;
    uint32_t checksum = 0;
};

const char* cpu_test_to_string(CpuTestId id);

CpuResult run_cpu_benchmark(CpuTestId id,
                            const char* cache_dir,
                            int duration_ms,
                            const std::atomic<bool>* cancel);

std::string cpu_result_to_json(const CpuResult& r);

} // namespace bench3d
