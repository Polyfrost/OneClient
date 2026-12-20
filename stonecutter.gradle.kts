plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "26.4-fabric"

stonecutter handlers {
    inherit("json5", "json")
}

stonecutter parameters {
    constants {
        match(current.project.substringAfterLast("-"), "fabric", "ornithe")
    }
    replacements {
        string(eval(current.version, ">= 1.21.11"), "identifier") {
            replace("ResourceLocation", "Identifier")
        }
        regex(eval(current.version, "< 1.21.11") && current.version != "1.8.9") {
            replace(
                "import net.minecraft.resources.Identifier(?!;)",
                "import net.minecraft.resources.ResourceLocation as Identifier",
                "import net.minecraft.resources.ResourceLocation as Identifier",
                "import net.minecraft.resources.Identifier",
            )
        }
        string(eval(current.version, "= 1.8.9")) {
            replace("net.minecraft.network.chat.", "org.polyfrost.oneconfig.internal.legacy.chat.")
            replace("net.minecraft.client.gui.screens.Screen", "net.minecraft.client.gui.screen.Screen")
            replace("net.minecraft.client.gui.screens.TitleScreen", "net.minecraft.client.gui.screen.menu.TitleScreen")
        }
    }
}

stonecutter tasks {
    order("runClient")
}
