package dev.oreslang;

import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.nodes.Node;

/** Give the isolated test target an engine, including in closed-world hybrid images. */
@TruffleLanguage.Registration(id = "struct-tier", name = "Atto struct test target")
public final class StructTierLanguage extends TruffleLanguage<TruffleLanguage.Env> {
    private static final LanguageReference<StructTierLanguage> REFERENCE =
            LanguageReference.create(StructTierLanguage.class);

    static StructTierLanguage current() { return REFERENCE.get((Node) null); }
    @Override protected Env createContext(Env env) { return env; }
}
