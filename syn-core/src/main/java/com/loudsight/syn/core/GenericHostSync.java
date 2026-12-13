package com.loudsight.syn.core;

import com.loudsight.scriptkit.Shell;
import com.loudsight.syn.core.worktree.WorktreeLayout;
import com.loudsight.syn.spi.HostSync;
import org.jspecify.annotations.Nullable;

/**
 * The host setup used when no plugin supplies a {@link HostSync}: no environment prelude, and a plain pull of the
 * checkout's current branch followed by a submodule sync and update, or, with {@code worktree.layout=repos}, by checking
 * out each library beside the checkout at the commit the pulled manifest pins.
 */
public final class GenericHostSync implements HostSync {

    private final @Nullable String manifest;

    /** For the superproject layout. */
    public GenericHostSync() {
        this.manifest = null;
    }

    private GenericHostSync(String manifest) {
        this.manifest = manifest;
    }

    /** The host setup for the layout the settings name. */
    public static GenericHostSync of(SynConfig config) {
        return WorktreeLayout.of(config) == WorktreeLayout.REPOS ? new GenericHostSync(WorktreeLayout.manifest(config))
                : new GenericHostSync();
    }

    @Override
    public String envPrelude() {
        return "";
    }

    @Override
    public String syncFragment() {
        if (manifest == null) {
            return "git pull -q\ngit submodule sync -q\ngit submodule update --init --recursive -q\n";
        }
        // git reads /dev/null, so that ssh under a fetch cannot swallow the script or the manifest.
        return "git pull -q\n"
                + "while IFS=\"$(printf '\\t')\" read -r name url commit rest; do\n"
                + "  case \"$name\" in ''|'#'*) continue ;; esac\n"
                + "  git -C \"../$name\" fetch -q < /dev/null\n"
                + "  git -C \"../$name\" checkout -q --detach \"$commit\" < /dev/null\n"
                + "done < " + Shell.quote(manifest) + "\n";
    }
}
