package io.github.kai.reader;

import com.tencent.tinker.loader.app.TinkerApplication;
import com.tencent.tinker.loader.shareutil.ShareConstants;

public final class ReaderApplication extends TinkerApplication {
    public ReaderApplication() {
        super(ShareConstants.TINKER_DEX_MASK, "io.github.kai.reader.ReaderDelegate");
    }
}
