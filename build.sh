#!/bin/sh
# One module, a handful of small dependencies. Gradle here would be ceremony.
#
# Netty and Mixin are on a Minecraft server's classpath already; they are only needed to
# compile against. No Minecraft: the mixin targets a class by name and overrides a Netty
# method, so nothing here needs the game to build.
set -e
cd "$(dirname "$0")"

[ -n "$JAVA_HOME" ] && PATH="$JAVA_HOME/bin:$PATH"
if ! command -v javac >/dev/null; then
	echo "need a JDK 21 on PATH (or JAVA_HOME set)" >&2
	exit 1
fi

LIBS=.toolchain
NETTY=4.1.97.Final       # what a 1.21.x server actually runs
FML=4.0.43
MIXIN=0.17.3+mixin.0.8.7
FABRIC_LOADER=0.16.14   # only for net.fabricmc.api, which is three interfaces

CENTRAL=https://repo1.maven.org/maven2
NEO=https://maven.neoforged.net/releases

# Fetched, not vendored: these are compile-time only and none of them belongs in git.
fetch() {
	[ -f "$LIBS/$1" ] && return 0
	mkdir -p "$LIBS"
	echo "fetching $1"
	curl -sSL --fail -o "$LIBS/$1.part" "$2"
	mv "$LIBS/$1.part" "$LIBS/$1"
}

for module in buffer transport codec common handler; do
	fetch "netty-$module.jar" \
		"$CENTRAL/io/netty/netty-$module/$NETTY/netty-$module-$NETTY.jar"
done
fetch fml.jar "$NEO/net/neoforged/fancymodloader/loader/$FML/loader-$FML.jar"
fetch sponge-mixin.jar "$NEO/net/fabricmc/sponge-mixin/$MIXIN/sponge-mixin-$MIXIN.jar"
fetch fabric-loader.jar \
	"https://maven.fabricmc.net/net/fabricmc/fabric-loader/$FABRIC_LOADER/fabric-loader-$FABRIC_LOADER.jar"

CP="$LIBS/netty-buffer.jar:$LIBS/netty-transport.jar:$LIBS/netty-codec.jar:$LIBS/netty-common.jar:$LIBS/netty-handler.jar:$LIBS/fml.jar:$LIBS/sponge-mixin.jar:$LIBS/fabric-loader.jar"

rm -rf out && mkdir -p out
# One jar for every loader. Each of them reads only its own descriptor and ignores the rest:
# NeoForge META-INF/neoforge.mods.toml, Fabric and Quilt fabric.mod.json. The entry classes are
# compiled against loader jars that are not there at runtime, which is fine - a loader only ever
# loads the one class its own descriptor names.
#
# -proc:none: the mixin annotation processor only exists to build a refmap, and NeoForge runs
# with Mojang's own names, so there is nothing to remap.
javac -proc:none -cp "$CP" -d out --release 21 \
	src/dev/unifiedmc/server/*.java \
	src/dev/unifiedmc/server/net/*.java \
	src/dev/unifiedmc/server/mixin/*.java \
	src/dev/unifiedmc/server/loader/*.java

java -ea -cp "out:$CP" dev.unifiedmc.server.UnifiedMcServer
jar --create --file unifiedmc-server.jar -C out . -C res .
echo "built $(pwd)/unifiedmc-server.jar"
