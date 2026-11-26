// Training can be stopped part-way (the phone came into use): it stops after the current step,
// reports "stopped", and writes no adapter.
#include <chrono>
#include <thread>
#include <vector>
#include <string>
#include <cstring>
#include <cmath>
using std::isnan;
#include "../org_futo_inputmethod_latin_xlm_AdapterTrainer.cpp"
#include <cstdio>

using namespace latinime;
static int steps_seen = 0;
static void onLoss(void *, float) { steps_seen++; }
static void onProgress(void *, float) {}

int main(int argc, char **argv) {
    if(argc < 2) { printf("usage: %s model.gguf\n", argv[0]); return 2; }
    const char *adapter = "/tmp/xlm_host_stop_test.lora";
    remove(adapter);
    auto *st = new AdapterTrainerState();
    st->baseModelPath = argv[1];
    st->loraCachePath = adapter;
    st->outputModelPath = "";
    st->outputScale = 1.0f;
    if(!st->Initialize()) { printf("trainer init failed\n"); return 1; }
    st->params.common.callbacks.loss = onLoss;
    st->params.common.callbacks.progress = onProgress;
    for(int i = 0; i < 400; i++) st->AddTrainingExample("I am meeting my friend number " + std::to_string(i) + " at the cafe later today ");
    st->SetPlan(200, 96, 4, 4);
    printf("planned %d steps\n", st->params.common.adam_n_iter);

    std::thread stopper([&] {
        while(steps_seen < 3) std::this_thread::sleep_for(std::chrono::milliseconds(20));
        st->stopRequested.store(true);
    });
    auto t0 = std::chrono::steady_clock::now();
    int r = st->Train();
    double s = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    stopper.join();
    FILE *f = fopen(adapter, "rb");
    printf("result %d after %d steps, %.1f s; adapter written: %s\n", r, steps_seen, s, f ? "yes" : "no");
    bool ok = r == 2 && steps_seen <= 5 && f == nullptr;
    if(f) fclose(f);
    printf(ok ? "PASS\n" : "FAIL\n");
    return ok ? 0 : 1;
}
