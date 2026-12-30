    if (ask && (!ikb_job.busy || __atomic_load_n(&ikb_job.done, __ATOMIC_ACQUIRE))) {
        const char *script = getenv("DM_KBD");   // answers without a box
        int asks = enter || enter_u8;
        ikb_job.kb = kb; ikb_job.max = max; ikb_job.r = 0; ikb_job.text[0] = 0; ikb_job.busy = 1;
        __atomic_store_n(&ikb_job.done, 0, __ATOMIC_RELEASE);
        pthread_t t;
        if (asks && !script && pthread_create(&t, NULL, ikb_ask, NULL) == 0) pthread_detach(t);
        else {
            if (asks && script) { snprintf(ikb_job.text, sizeof ikb_job.text, "%s", script); ikb_job.r = 1; }
            __atomic_store_n(&ikb_job.done, 1, __ATOMIC_RELEASE);
        }
    }
    if (!ikb_job.busy || !__atomic_load_n(&ikb_job.done, __ATOMIC_ACQUIRE) || ikb_job.kb != kb) return i >= 0 ? g_ikb[i].state : 0;
    ikb_job.busy = 0;
    char text[502 * 3 + 1]; int r = ikb_job.r; max = ikb_job.max;
    memcpy(text, ikb_job.text, sizeof text);
    int shown = 0;
    pthread_mutex_lock(&g_ikb_mu);
    if (i >= 0 && g_ikb[i].kb == kb) {
        shown = g_ikb[i].state == 3;   // the game may have hidden the keyboard meanwhile
        fn = g_ikb[i].cancel; enter = g_ikb[i].enter; changed = g_ikb[i].changed;
        enter_u8 = g_ikb[i].enter_u8; changed_u8 = g_ikb[i].changed_u8; u8 = g_ikb[i].utf8_mode;
    }
    pthread_mutex_unlock(&g_ikb_mu);
    if (!shown) return i >= 0 ? g_ikb[i].state : 0;
