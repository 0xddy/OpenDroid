// Deterministic checks for the ASG active-wait policy, independent of timing.
#include "asg_progress.h"

#include <cassert>
#include <initializer_list>

int main() {
    for (const int base : {48000, 80000}) {
        asg_progress::SpinHistory history;
        asg_progress::SpinHistory other;
        for (int step = 0; step < 8; ++step) {
            assert(history.budget(base) == (base >> (step / 2)));
            history.parked(500000);
        }
        for (int step = 0; step < 64; ++step) {
            assert(history.budget(base) == base / 16);
            history.parked(1000000);
        }
        assert(other.budget(base) == base);
        history.hit();
        assert(history.budget(base) == base);
        history.parked(499999);
        for (int step = 0; step < 8; ++step) {
            assert(history.budget(base) == 2 * base);
            history.hit();
        }
        assert(history.budget(base) == base);
        for (int step = 0; step < 32; ++step) {
            history.parked(0);
            assert(history.budget(base) == 2 * base);
            history.parked(1000000);
            assert(history.budget(base) == base);
        }
    }
}
