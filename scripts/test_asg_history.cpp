// Deterministic checks for the ASG active-wait policy, independent of timing.
#include "asg_progress.h"

#include <cassert>
#include <initializer_list>

int main() {
    for (const int ceiling : {48000, 80000}) {
        asg_progress::SpinHistory history;
        asg_progress::SpinHistory other;
        for (int step = 0; step < 8; ++step) {
            assert(history.budget(ceiling) == (ceiling >> (step / 2)));
            history.record(false);
        }
        for (int step = 8; step < 64; ++step) {
            const int expected = step % 16 == 15 ? ceiling : ceiling / 16;
            assert(history.budget(ceiling) == expected);
            history.record(false);
        }
        assert(other.budget(ceiling) == ceiling);
        history.record(true);
        assert(history.budget(ceiling) == ceiling / 4);
        history.record(true);
        assert(history.budget(ceiling) == ceiling);
        for (int step = 0; step < 32; ++step) {
            history.record(false);
            history.record(true);
            assert(history.budget(ceiling) == ceiling);
        }
    }
}
