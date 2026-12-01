package org.dreeam.leaf.version;

import com.destroystokyo.paper.util.VersionFetcher;
import io.papermc.paper.ServerBuildInfo;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jspecify.annotations.NullMarked;

/** Diffract: no update check over the network; {@code /version} links to the releases page. */
@NullMarked
public class LeafVersionFetcher implements VersionFetcher {

    public static final String DOWNLOAD_PAGE = "https://github.com/HabsW/DiffractMC/releases";

    @Override
    public long getCacheTime() {
        return 720000;
    }

    @Override
    public Component getVersionMessage() {
        return Component.text("Diffract " + diffract.DiffractVersion.VERSION + ", " + ServerBuildInfo.buildInfo().asString(ServerBuildInfo.StringRepresentation.VERSION_SIMPLE) + ". New versions: ")
            .append(Component.text(DOWNLOAD_PAGE, NamedTextColor.GREEN).clickEvent(ClickEvent.openUrl(DOWNLOAD_PAGE)));
    }
}
