// one text box at a time, on a thread of its own: Calc keeps returning "shown" until it is answered
static struct { const void *kb; int busy, done, r, max; char text[502 * 3 + 1]; } ikb_job;
static void *ikb_ask(void *unused) {
    (void)unused;
    ikb_job.r = front_text_input("", "", "", "", ikb_job.max, ikb_job.text, sizeof ikb_job.text);
    __atomic_store_n(&ikb_job.done, 1, __ATOMIC_RELEASE);
    return NULL;
}
