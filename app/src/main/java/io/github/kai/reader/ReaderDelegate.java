package io.github.kai.reader;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import com.tencent.tinker.entry.DefaultApplicationLike;
import com.tencent.tinker.lib.listener.DefaultPatchListener;
import com.tencent.tinker.lib.patch.UpgradePatch;
import com.tencent.tinker.lib.reporter.DefaultLoadReporter;
import com.tencent.tinker.lib.reporter.DefaultPatchReporter;
import com.tencent.tinker.lib.tinker.TinkerInstaller;

public final class ReaderDelegate extends DefaultApplicationLike {
    public ReaderDelegate(Application app, int flags, boolean verify, long elapsed, long start, Intent result) {
        super(app, flags, verify, elapsed, start, result);
    }

    @Override public void onBaseContextAttached(Context base) {
        super.onBaseContextAttached(base);
        Application app = getApplication();
        TinkerInstaller.install(this, new DefaultLoadReporter(app), new DefaultPatchReporter(app),
            new DefaultPatchListener(app), ReaderPatchResultService.class, new UpgradePatch());
    }
}
