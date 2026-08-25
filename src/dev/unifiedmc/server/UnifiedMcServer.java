package dev.unifiedmc.server;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import com.sun.net.httpserver.HttpServer;
import dev.unifiedmc.server.net.PortSharing;
import dev.unifiedmc.server.net.SmallHttpServer;

/**
 * Serves this server's own mods to UnifiedMC clients.
 *
 * The server is both the source of truth and the CDN: no Modrinth, no CurseForge, no guessing
 * which project a jar came from. Whatever sits in mods/ is what the client gets.
 *
 * Deliberately touches no Minecraft class, and since the loader entry points moved out of it, no
 * loader class either - only the JDK. That is what makes it portable: a client mod is welded to
 * one Minecraft version through mappings and mixins, this one is the same class on every loader,
 * started by a different three-line entry point each time.
 */
public class UnifiedMcServer {
	private static final String CONFIG = "config/unifiedmc.properties";
	private static final String OUR_CONFIG = "unifiedmc.properties";
	private static final int BACKLOG = 16;

	/** Loaded by this server and also sent to clients: the shared pack. */
	private static final Path MODS = Path.of("mods");

	/**
	 * Sent to clients and never loaded here.
	 *
	 * A client mod in mods/ is how a NeoForge server dies on startup, so shaders, minimaps and
	 * anything else client-only lives in its own directory that the loader does not scan. Drop a
	 * jar in, restart, done - that is the whole "define which client mods are needed" mechanism.
	 */
	private static final Path CLIENT_MODS = Path.of("unifiedmc/client");

	/**
	 * Config that overrides what config/ says, for files where the two sides legitimately differ.
	 *
	 * A client mod never ran on this server, so its config here is whatever default got written -
	 * FancyMenu's, for instance, has no TitleScreen entry, because nothing ever customised one.
	 * Same names, different content, and shipping the server's copy gives every player the
	 * default menu.
	 */
	private static final Path CLIENT_CONFIG = Path.of("unifiedmc/client-config");

	/** Modpacks that need matching configs break without this; the client gets them too. */
	private static final Path CONFIG_DIR = Path.of("config");

	/**
	 * Datapacks meant for clients, overriding a world datapack of the same name.
	 *
	 * The world's own datapacks go out too: the client gets the same recipes and loot tables, so
	 * a recipe viewer shows the truth instead of vanilla's, and a copy opened in singleplayer is
	 * the same world. They are data, never code, so nothing here can run on a client.
	 */
	private static final Path CLIENT_DATAPACKS = Path.of("unifiedmc/client-datapacks");

	/** Textures the pack expects everyone to see. Client-side by definition. */
	private static final Path CLIENT_RESOURCEPACKS = Path.of("unifiedmc/client-resourcepacks");

	/** Shaderpacks, installed into shaderpacks/ - Iris and OptiFine both read that directory. */
	private static final Path CLIENT_SHADERS = Path.of("unifiedmc/client-shaders");

	/**
	 * Where a pack that is a directory on disk becomes the single file a client can download.
	 *
	 * A manifest entry is one name and one hash; a directory is neither. Zipping it here beats
	 * telling the admin to zip it by hand, because world/datapacks/ is full of directories.
	 */
	private static final Path CACHE = Path.of("unifiedmc/cache");

	/**
	 * One name per line: things clients must NOT get. Matches a jar filename in mods/ or a path
	 * under config/.
	 *
	 * config/ becomes readable by anyone who can reach this port, so a webhook url or an api token
	 * in there belongs on this list.
	 */
	private static final Path SERVER_ONLY = Path.of("unifiedmc/server-only.txt");

	/** Backups and per-world state are not configuration; nobody else has any use for them. */
	private static final String[] NOT_CONFIG = {".bak", ".old", ".tmp", ".dat_old", ".log"};

	/** Directories under config/ holding one player's own state rather than the pack's settings. */
	private static final String[] PRIVATE_DIRS = {"jei/world/", "ftbchunks/", "ftbteams/"};

	/**
	 * The timestamp every entry of a built zip gets: mid-1980, comfortably inside the range a
	 * zip can record in any timezone. Any fixed instant does; the file's own modification time
	 * does not, because then copying the pack changes the hash.
	 */
	private static final long FIXED_ZIP_TIME = 331_214_400_000L;

	/** Never ship ourselves - we are the publisher, the client has no use for us. */
	private static final String SELF = "unifiedmc-server";

	/** Short enough to guess is worse than none, because it looks like security. */
	private static final int MIN_TOKEN_LENGTH = 32;

	/** A jar nobody should be able to make us hold in memory. */
	private static final int MAX_UPLOAD_BYTES = 64 * 1024 * 1024;

	/**
	 * Wrong tokens allowed in one minute before the endpoint stops answering at all.
	 *
	 * Not a sleep: this runs on one of Minecraft's own event-loop threads, and parking that for a
	 * second per wrong guess hands anyone a way to stall connections to the game. A sleep is not a
	 * rate limit either - a thousand parallel requests all read the same timestamp, wait the same
	 * second at the same time, and all get their guess in.
	 */
	private static final int MAX_FAILURES_PER_MINUTE = 10;

	private byte[] adminToken;
	/** Kept so a rescan can rebuild the manifest without re-reading the file. */
	private Properties config;
	/** Which minute the count below belongs to. */
	private final java.util.concurrent.atomic.AtomicLong failureWindow =
			new java.util.concurrent.atomic.AtomicLong(-1);
	private final java.util.concurrent.atomic.AtomicInteger failures =
			new java.util.concurrent.atomic.AtomicInteger();

	/** hash -> file, for serving. Holds mods AND configs, so it must never be the manifest source. */
	private final Map<String, Path> byHash = new HashMap<>();
	/** hash -> filename, the mods and only the mods */
	private final Map<String, String> modFiles = new LinkedHashMap<>();
	/** relative path under config/ -> hash, so the client knows where each file goes */
	private final Map<String, String> configFiles = new LinkedHashMap<>();
	/** those of them that came from client-config/ and must win over whatever is on the client */
	private final Set<String> forcedConfig = new HashSet<>();
	/** filename -> hash, for the three categories the client installs by name, not by path */
	private final Map<String, String> datapacks = new LinkedHashMap<>();
	private final Map<String, String> resourcepacks = new LinkedHashMap<>();
	private final Map<String, String> shaders = new LinkedHashMap<>();
	private volatile String manifest = "{}";

	/**
	 * Start the publisher, once, whichever loader got here first.
	 *
	 * Every loader entry point calls this. Guarded because a jar carrying descriptors for more
	 * than one of them can, on a loader that reads two of those, be asked to start twice - and
	 * the second attempt would fail on a port that is already bound and look like a real fault.
	 */
	private static volatile UnifiedMcServer running;

	/**
	 * Whether this loader can put the sniffer in front of Minecraft's own decoders.
	 *
	 * The mixin that does it names its target class outright, and that name is Mojang's - which
	 * is what NeoForge and Forge run with. Fabric runs on intermediary names, where the same
	 * string matches nothing, so there the game port is not ours to share. The entry point knows
	 * which loader it is; nothing else here can find out.
	 */
	private static volatile boolean canShareGamePort = true;

	public static synchronized void boot(boolean sharesGamePort) {
		if (running != null) {
			return;
		}
		canShareGamePort = sharesGamePort;
		running = new UnifiedMcServer();
	}

	public UnifiedMcServer() {
		try {
			start(load());
		} catch (IOException | RuntimeException e) {
			// A broken publisher must never take the game server down with it. Players can still
			// play; they just have to install mods the old way until this is fixed.
			System.err.println("[unifiedmc] not publishing: " + e);
			e.printStackTrace();
		}
	}

	private Properties load() throws IOException {
		Properties config = new Properties();
		Path file = Path.of(CONFIG);
		if (Files.exists(file)) {
			try (var in = Files.newInputStream(file)) {
				config.load(in);
			}
		}

		config.putIfAbsent("port", "25566");
		config.putIfAbsent("loader", "neoforge");
		// Empty means every interface. Set it to 127.0.0.1 and share-game-port=false when the
		// only way in should be an ssh tunnel - and write it down, so the option is findable.
		config.putIfAbsent("bind", "");

		// Not getProperty(key, detect...): Java evaluates that argument whether the key is
		// present or not, so a configured version would still go looking on disk - and fail
		// anywhere the loader is not installed the way we expect.
		String loaderVersion = config.getProperty("loader-version");
		if (loaderVersion == null || loaderVersion.isBlank()) {
			loaderVersion = detectNeoforgeVersion();
			config.setProperty("loader-version", loaderVersion);
		}
		config.putIfAbsent("minecraft", minecraftFor(loaderVersion));

		if (!Files.exists(file)) {   // leave the admin something to edit
			Files.createDirectories(file.getParent());
			try (var out = Files.newOutputStream(file)) {
				config.store(out, "UnifiedMC - what this server tells clients to install");
			}
		}
		return config;
	}

	/** A NeoForge server has exactly one of these on disk, and it is the version it is running. */
	private static String detectNeoforgeVersion() throws IOException {
		Path dir = Path.of("libraries/net/neoforged/neoforge");
		try (DirectoryStream<Path> found = Files.newDirectoryStream(dir)) {
			for (Path candidate : found) {
				return candidate.getFileName().toString();
			}
		}
		throw new IOException("cannot find a neoforge version under " + dir
				+ " - set loader-version in " + CONFIG);
	}

	/** NeoForge numbers itself after the Minecraft it targets: 21.1.247 is 1.21.1, 21.0.x is 1.21. */
	static String minecraftFor(String neoforgeVersion) {
		String[] part = neoforgeVersion.split("\\.");
		if (part.length < 2) {
			throw new IllegalArgumentException("odd neoforge version: " + neoforgeVersion);
		}
		return "0".equals(part[1]) ? "1." + part[0] : "1." + part[0] + "." + part[1];
	}

	private void start(Properties config) throws IOException {
		prepareLayout();
		publish(config);
		serve(config);
	}

	/** Read what is on disk and turn it into the manifest. Called again by /admin/rescan. */
	private void publish(Properties config) throws IOException {
		this.config = config;
		scan();

		StringBuilder mods = new StringBuilder();
		for (Map.Entry<String, String> mod : modFiles.entrySet()) {
			if (mods.length() > 0) {
				mods.append(',');
			}
			// relative: the client resolves it against whatever address it reached us on, so this
			// works behind any hostname, port forward or proxy without being told about it
			mods.append(String.format("{\"name\":%s,\"sha1\":\"%s\",\"url\":\"/mods/%s\"}",
					quote(mod.getValue()), mod.getKey(), mod.getKey()));
		}
		StringBuilder configs = new StringBuilder();
		for (Map.Entry<String, String> file : configFiles.entrySet()) {
			if (configs.length() > 0) {
				configs.append(',');
			}
			configs.append(String.format(
					"{\"path\":%s,\"sha1\":\"%s\",\"url\":\"/config/%s\",\"force\":%s}",
					quote(file.getKey()), file.getValue(), file.getValue(),
					forcedConfig.contains(file.getKey())));
		}
		manifest = String.format(
				"{\"minecraft\":%s,\"loader\":{\"type\":%s,\"version\":%s},"
						+ "\"mods\":[%s],\"config\":[%s],"
						+ "\"datapacks\":[%s],\"resourcepacks\":[%s],\"shaders\":[%s]}",
				quote(config.getProperty("minecraft")), quote(config.getProperty("loader")),
				quote(config.getProperty("loader-version")), mods, configs,
				entries(datapacks, "datapacks"), entries(resourcepacks, "resourcepacks"),
				entries(shaders, "shaders"));
	}

	/** The manifest shape mods already uses, for the categories that are addressed by name. */
	private static String entries(Map<String, String> byName, String route) {
		StringBuilder out = new StringBuilder();
		for (Map.Entry<String, String> file : byName.entrySet()) {
			if (out.length() > 0) {
				out.append(',');
			}
			out.append(String.format("{\"name\":%s,\"sha1\":\"%s\",\"url\":\"/%s/%s\"}",
					quote(file.getKey()), file.getValue(), route, file.getValue()));
		}
		return out.toString();
	}

	/**
	 * Everything behind /admin/. Off unless a token is configured - not a default token, not a
	 * warning, absent. A write endpoint that is on by default is on for everyone who never read
	 * about it.
	 */
	private SmallHttpServer.Response admin(String action, String query, String authorization,
			byte[] body, String from) throws IOException {
		if (adminToken == null) {
			return SmallHttpServer.Response.text(404, "no such route");
		}
		if (!authorised(authorization, from)) {
			return SmallHttpServer.Response.text(401, "no");
		}

		Map<String, String> values = parseQuery(query);
		String name = values.get("name");
		String area = values.getOrDefault("area", "client");
		// Resolved inside the arms that take a name, not here: rescan carries none, and
		// Path.resolve(null) is a NullPointerException, which is not an IOException, which
		// means it escapes route() and Netty answers by closing the socket. That is why
		// rescan - the one command the documentation tells everybody to run - never worked.

		switch (action) {
			case "upload" -> {
				String expected = values.get("sha1");
				Path target = isPlainFileName(name) ? adminTarget(area, name) : null;
				if (target == null || expected == null) {
					return SmallHttpServer.Response.text(400,
							"name must be a plain .jar filename, sha1 is required");
				}
				if (body.length > MAX_UPLOAD_BYTES) {
					return SmallHttpServer.Response.text(413,
							"larger than " + (MAX_UPLOAD_BYTES / 1024 / 1024) + " MB");
				}
				// Not about trust: a truncated upload would leave a corrupt jar the server loads.
				String got = sha1(body);
				if (!MessageDigest.isEqual(got.getBytes(StandardCharsets.UTF_8),
						expected.getBytes(StandardCharsets.UTF_8))) {
					return SmallHttpServer.Response.text(422, "hash mismatch: got " + got);
				}
				Files.createDirectories(target.getParent());
				Path temporary = target.resolveSibling(name + ".part");
				Files.write(temporary, body);
				Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				System.out.println("[unifiedmc] stored " + target);
				return SmallHttpServer.Response.text(200, "stored " + target);
			}
			case "delete" -> {
				Path target = isPlainFileName(name) ? adminTarget(area, name) : null;
				if (target == null) {
					return SmallHttpServer.Response.text(400, "name must be a plain .jar filename");
				}
				boolean gone = Files.deleteIfExists(target);
				System.out.println("[unifiedmc] " + (gone ? "removed " : "no such file ") + target);
				return SmallHttpServer.Response.text(gone ? 200 : 404,
						gone ? "removed " + name : "not here");
			}
			case "rescan" -> {
				byHash.clear();
				modFiles.clear();
				configFiles.clear();
				forcedConfig.clear();
				datapacks.clear();
				resourcepacks.clear();
				shaders.clear();
				publish(config);
				return SmallHttpServer.Response.text(200,
						modFiles.size() + " mods, " + configFiles.size() + " config files, "
								+ datapacks.size() + " datapacks, " + resourcepacks.size()
								+ " resourcepacks, " + shaders.size() + " shaders");
			}
			default -> {
				return SmallHttpServer.Response.text(404, "no such action");
			}
		}
	}

	/**
	 * Constant-time comparison: equals() returns as soon as two bytes differ, which hands the
	 * length and every correct prefix to anyone willing to measure.
	 *
	 * The argument order is load-bearing - isEqual walks the first argument's length - so the
	 * token goes first and the presented bytes second.
	 */
	private boolean authorised(String header, String from) {
		long minute = System.currentTimeMillis() / 60_000;
		if (failureWindow.getAndSet(minute) != minute) {
			failures.set(0);
		}
		if (failures.get() >= MAX_FAILURES_PER_MINUTE) {
			return false;   // the window is shut; even the right token waits it out
		}

		String presented = header != null && header.startsWith("Bearer ")
				? header.substring("Bearer ".length())
				: "";
		if (MessageDigest.isEqual(adminToken, presented.getBytes(StandardCharsets.UTF_8))) {
			return true;
		}
		// one line per failure, capped: a scan should be visible, not the whole log
		if (failures.incrementAndGet() <= MAX_FAILURES_PER_MINUTE) {
			System.err.println("[unifiedmc] rejected an admin request from " + from);
		}
		return false;
	}

	/** The one handler both ways in share. Keeps port sharing and the own port honest. */
	private SmallHttpServer.Response route(String method, String target, String authorization,
			byte[] body, String from) {
		int question = target.indexOf('?');
		String path = question < 0 ? target : target.substring(0, question);
		String query = question < 0 ? "" : target.substring(question + 1);

		try {
			if (path.equals("/unifiedmc.json")) {
				return new SmallHttpServer.Response(200, "application/json",
						manifest.getBytes(StandardCharsets.UTF_8));
			}
			if (path.startsWith("/mods/") || path.startsWith("/config/")
					|| path.startsWith("/datapacks/") || path.startsWith("/resourcepacks/")
					|| path.startsWith("/shaders/")) {
				String hash = path.substring(path.lastIndexOf('/') + 1);
				Path file = byHash.get(hash);
				if (file == null || !Files.isRegularFile(file)) {
					return SmallHttpServer.Response.text(404, "not here");
				}
				return new SmallHttpServer.Response(200, "application/java-archive",
						Files.readAllBytes(file));
			}
			if (path.startsWith("/admin/")) {
				// A state-changing url a browser can be pointed at lands in history, in proxy
				// logs and in whatever else records urls. POST keeps it out of all of them.
				if (!"POST".equals(method)) {
					return SmallHttpServer.Response.text(405, "use POST");
				}
				return admin(path.substring("/admin/".length()), query, authorization, body, from);
			}
		} catch (IOException e) {
			return SmallHttpServer.Response.text(500, "failed: " + e);
		} catch (RuntimeException e) {
			// A malformed query - "?name=%zz" throws out of URLDecoder - must come back as an
			// answer. Left to escape, Netty closes the socket and the client sees a reset with
			// no reason in it at all.
			return SmallHttpServer.Response.text(400, "bad request: " + e);
		}
		return SmallHttpServer.Response.text(404, "no such route");
	}

	/** Set once the publisher is ready. The routing is shared; the handler is not. */
	private static volatile SmallHttpServer.Responder sharedResponder;

	/**
	 * A fresh handler per connection.
	 *
	 * PortSharing keeps state - it removes itself once it has decided - so one instance cannot
	 * be in two pipelines. Netty says so plainly, and marking it @Sharable to quiet that down
	 * would be answering the wrong question.
	 */
	/** Complain once, not once per connection - a broken sniffer would otherwise fill the log. */
	private static final java.util.concurrent.atomic.AtomicBoolean SNIFFER_REPORTED =
			new java.util.concurrent.atomic.AtomicBoolean();

	public static void reportSnifferFailure(Throwable failure) {
		if (SNIFFER_REPORTED.compareAndSet(false, true)) {
			System.err.println("[unifiedmc] cannot share the game port, falling back to our own: "
					+ failure);
			failure.printStackTrace();
		}
	}

	public static PortSharing newPortSharingHandler() {
		SmallHttpServer.Responder responder = sharedResponder;
		return responder == null ? null : new PortSharing(responder);
	}

	private void serve(Properties config) throws IOException {
		String token = config.getProperty("admin-token", "").trim();
		if (token.length() >= MIN_TOKEN_LENGTH) {
			this.adminToken = token.getBytes(StandardCharsets.UTF_8);
		} else if (!token.isEmpty()) {
			System.err.println("[unifiedmc] admin-token is shorter than " + MIN_TOKEN_LENGTH
					+ " characters; remote control stays off");
		}

		// The game port answers this too, through the mixin. Set before anything can connect.
		sharedResponder = this::route;

		boolean shared = canShareGamePort
				&& "true".equalsIgnoreCase(config.getProperty("share-game-port", "true"));
		if (shared) {
			System.out.println("[unifiedmc] publishing on the game port"
					+ (adminToken != null ? ", remote control enabled" : ""));
		} else if (!canShareGamePort) {
			// Said plainly, because it decides whether this works on hosting that hands out one
			// port: there, without the game port, there is nowhere else to answer.
			System.out.println("[unifiedmc] this loader cannot share the game port; "
					+ "clients reach the manifest on the port below");
		}

		// The own port stays available: a proxy in front of the game port may not pass anything
		// it does not recognise, and this is the way out when it does not.
		String ownPort = config.getProperty("port", "").trim();
		if (!ownPort.isEmpty() && !"0".equals(ownPort)) {
			try {
				startOwnPort(Integer.parseInt(ownPort), config.getProperty("bind", "").trim());
			} catch (IOException | NumberFormatException e) {
				// Not fatal when the game port already works - and a taken port is the normal
				// case on hosting that only allocates one.
				System.out.println("[unifiedmc] own port " + ownPort + " unavailable (" + e
						+ "); the game port still serves");
			}
		}
	}

	private void startOwnPort(int port, String bind) throws IOException {
		// com.sun's server has no request timeout at all unless this is set, and its handler
		// reads the whole declared body before anything looks at the token - so one connection
		// sending a byte a minute holds a thread for as long as it likes.
		System.setProperty("sun.net.httpserver.maxReqTime", "30");
		InetSocketAddress address =
				bind.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(bind, port);
		HttpServer http = HttpServer.create(address, BACKLOG);
		http.createContext("/", exchange -> {
			byte[] body;
			try (var in = exchange.getRequestBody()) {
				body = in.readNBytes(MAX_UPLOAD_BYTES + 1);
			}
			SmallHttpServer.Response response = route(
					exchange.getRequestMethod(),
					exchange.getRequestURI().getRawPath()
							+ (exchange.getRequestURI().getRawQuery() == null ? ""
									: "?" + exchange.getRequestURI().getRawQuery()),
					exchange.getRequestHeaders().getFirst("Authorization"),
					body,
					String.valueOf(exchange.getRemoteAddress()));
			exchange.getResponseHeaders().set("Content-Type", response.contentType());
			exchange.sendResponseHeaders(response.status(), response.body().length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(response.body());
			}
		});
		// null is a single dispatcher thread, which one slow request owns for its whole life
		http.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
		http.start();
		System.out.println("[unifiedmc] also on "
				+ (bind.isEmpty() ? "port " + port : bind + ":" + port));
	}

	private void scan() throws IOException {
		Set<String> skip = serverOnly();
		int shared = collect(MODS, skip);
		int clientOnly = collect(CLIENT_MODS, skip);
		int configs = collectConfig(skip);
		// world/datapacks first, so a client-datapacks/ entry of the same name overrides it,
		// exactly the way client-config/ overrides config/
		collectPacks(worldDatapacks(), datapacks, skip, "pack.mcmeta");
		collectPacks(CLIENT_DATAPACKS, datapacks, skip, "pack.mcmeta");
		collectPacks(CLIENT_RESOURCEPACKS, resourcepacks, skip, "pack.mcmeta");
		collectPacks(CLIENT_SHADERS, shaders, skip, "shaders");
		pruneCache();
		System.out.println("[unifiedmc] " + shared + " shared, " + clientOnly + " client-only, "
				+ configs + " config files, " + datapacks.size() + " datapacks, "
				+ resourcepacks.size() + " resourcepacks, " + shaders.size() + " shaders, "
				+ skip.size() + " held back");
		if (configs > 0) {
			// Nobody reads a javadoc before starting a server. Anyone who can reach this port
			// can download every one of those files, and a modded config/ is where tokens live.
			System.out.println("[unifiedmc] those " + configs + " config files are downloadable"
					+ " by anyone who can reach this port; name secrets in " + SERVER_ONLY
					+ " (a line ending in / holds back a whole directory)");
		}
		if (modFiles.size() != shared + clientOnly) {
			throw new IOException("mod list is " + modFiles.size() + " but only " + (shared + clientOnly)
					+ " jars were collected - configs must never leak into it");
		}
	}

	private int collect(Path dir, Set<String> skip) throws IOException {
		if (!Files.isDirectory(dir)) {
			return 0;
		}
		int taken = 0;
		try (DirectoryStream<Path> found = Files.newDirectoryStream(dir, "*.jar")) {
			for (Path jar : found) {
				String name = jar.getFileName().toString();
				if (name.startsWith(SELF) || skip.contains(name)) {
					continue;
				}
				// A filename is not automatically safe just because it came off our own disk:
				// a newline in it survives quote() and makes the manifest invalid json, which
				// stops every client from syncing rather than only this one file.
				if (!isPlainFileName(name)) {
					System.out.println("[unifiedmc] skipping " + jar + " - unusable filename");
					continue;
				}
				String hash = sha1(jar);
				byHash.put(hash, jar);
				modFiles.put(hash, name);
				taken++;
			}
		}
		return taken;
	}

	/**
	 * Zips shipped by name: datapacks, resource packs and shaders.
	 *
	 * A pack may be a directory as well as a zip - world/datapacks/ is usually full of them -
	 * so a directory holding {@code marker} is zipped into {@link #CACHE} and published as
	 * {@code <name>.zip}. A directory without the marker is not a pack at all, and saying so is
	 * more use than a manifest entry nobody can install.
	 */
	private void collectPacks(Path dir, Map<String, String> into, Set<String> skip, String marker)
			throws IOException {
		if (!Files.isDirectory(dir)) {
			return;
		}
		try (DirectoryStream<Path> found = Files.newDirectoryStream(dir)) {
			for (Path entry : found) {
				String name = entry.getFileName().toString();
				if (held(skip, name)) {
					continue;
				}
				Path file = entry;
				if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
					if (!Files.exists(entry.resolve(marker))) {
						System.out.println("[unifiedmc] skipping " + entry + " - no " + marker
								+ " in it, so it is not a pack");
						continue;
					}
					file = zipped(entry, CACHE);
					name = name + ".zip";
				} else if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
						|| !name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
					continue;   // a readme, a symlink out of the directory, a leftover .part
				}
				if (!isPlainName(name)) {
					System.out.println("[unifiedmc] skipping " + entry + " - unusable filename");
					continue;
				}
				String hash = sha1(file);
				byHash.put(hash, file);
				into.put(name, hash);   // a later directory overrides an earlier one by name
			}
		}
	}

	/**
	 * One directory, one deterministic zip named after its hash.
	 *
	 * Sorted entries and one fixed timestamp are the whole point: the same directory has to come
	 * out byte-identical on every scan, or the sha1 moves and every client downloads a datapack
	 * it already has.
	 */
	static Path zipped(Path dir, Path cache) throws IOException {
		Files.createDirectories(cache);
		Path temporary = cache.resolve(sha1(dir.toString().getBytes(StandardCharsets.UTF_8))
				+ ".part");
		List<Path> files;
		try (Stream<Path> walk = Files.walk(dir)) {
			files = walk.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).sorted()
					.toList();
		}
		try (java.util.zip.ZipOutputStream zip =
				new java.util.zip.ZipOutputStream(Files.newOutputStream(temporary))) {
			for (Path file : files) {
				java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(
						dir.relativize(file).toString().replace('\\', '/'));
				entry.setTime(FIXED_ZIP_TIME);
				zip.putNextEntry(entry);
				Files.copy(file, zip);
				zip.closeEntry();
			}
		}
		Path target = cache.resolve(sha1(temporary) + ".zip");
		Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		return target;
	}

	/** Zips we built for directories that have since changed or gone would pile up forever. */
	private void pruneCache() throws IOException {
		if (!Files.isDirectory(CACHE)) {
			return;
		}
		try (DirectoryStream<Path> found = Files.newDirectoryStream(CACHE)) {
			for (Path file : found) {
				String name = file.getFileName().toString();
				int dot = name.lastIndexOf('.');
				if (!byHash.containsKey(dot > 0 ? name.substring(0, dot) : name)) {
					Files.deleteIfExists(file);
				}
			}
		}
	}

	/** The world directory is named in server.properties, and renaming it is common enough. */
	static Path worldDatapacks() {
		String level = "world";
		Path file = Path.of("server.properties");
		if (Files.isRegularFile(file)) {
			Properties server = new Properties();
			try (var in = Files.newInputStream(file)) {
				server.load(in);
				level = server.getProperty("level-name", level).trim();
			} catch (IOException | RuntimeException e) {
				level = "world";   // unreadable or malformed: the default is still the usual name
			}
		}
		return Path.of(level.isEmpty() ? "world" : level, "datapacks");
	}

	private int collectConfig(Set<String> skip) throws IOException {
		gatherConfig(CONFIG_DIR, skip);
		gatherConfig(CLIENT_CONFIG, skip);   // same relative path wins, so this overrides
		forcedConfig.addAll(clientConfigPaths());
		return configFiles.size();
	}

	private Set<String> clientConfigPaths() throws IOException {
		Set<String> paths = new HashSet<>();
		if (!Files.isDirectory(CLIENT_CONFIG)) {
			return paths;
		}
		try (Stream<Path> walk = Files.walk(CLIENT_CONFIG)) {
			walk.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).forEach(file ->
					paths.add(CLIENT_CONFIG.relativize(file).toString().replace('\\', '/')));
		}
		return paths;
	}

	/**
	 * Whether server-only.txt holds this path back.
	 *
	 * A directory has to be nameable: config/ is where mods keep webhook urls and api tokens,
	 * they keep them in a directory of their own, and an exact-string match cannot hold back
	 * "dcintegration/" at all.
	 */
	static boolean held(Set<String> skip, String relative) {
		for (String entry : skip) {
			String name = entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry;
			if (relative.equals(name) || relative.startsWith(name + "/")) {
				return true;
			}
		}
		return false;
	}

	private void gatherConfig(Path root, Set<String> skip) throws IOException {
		if (!Files.isDirectory(root)) {
			return;
		}
		// NOFOLLOW_LINKS: walk() does not follow directory links, but isRegularFile does, so
		// "config/x -> /etc/passwd" would otherwise be an unauthenticated download
		try (Stream<Path> walk = Files.walk(root)) {
			for (Path file : (Iterable<Path>) walk
					.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))::iterator) {
				String relative = root.relativize(file).toString().replace('\\', '/');
				if (relative.equals(OUR_CONFIG) || held(skip, relative)
						|| skip.contains(file.getFileName().toString())
						|| isPrivate(relative)) {
					continue;
				}
				String hash = sha1(file);
				byHash.put(hash, file);
				configFiles.put(relative, hash);
			}
		}
	}

	static boolean isPrivate(String relative) {
		String lower = relative.toLowerCase(java.util.Locale.ROOT);
		for (String suffix : NOT_CONFIG) {
			if (lower.endsWith(suffix)) {
				return true;
			}
		}
		for (String dir : PRIVATE_DIRS) {
			if (lower.startsWith(dir)) {
				return true;
			}
		}
		return false;
	}

	/** Mods this server needs but a client must never see - they would only crash it or bloat it. */
	private static Set<String> serverOnly() throws IOException {
		Set<String> held = new HashSet<>();
		if (!Files.isRegularFile(SERVER_ONLY)) {
			return held;
		}
		for (String line : Files.readAllLines(SERVER_ONLY)) {
			String name = line.trim();
			if (!name.isEmpty() && !name.startsWith("#")) {
				held.add(name);
			}
		}
		return held;
	}

	/** Leave the admin the directories, so the layout explains itself without documentation. */
	private static void prepareLayout() throws IOException {
		Files.createDirectories(CLIENT_MODS);
		Files.createDirectories(CLIENT_CONFIG);
		Files.createDirectories(CLIENT_DATAPACKS);
		Files.createDirectories(CLIENT_RESOURCEPACKS);
		Files.createDirectories(CLIENT_SHADERS);
		if (!Files.exists(SERVER_ONLY)) {
			Files.write(SERVER_ONLY, List.of(
					"# One jar filename per line: mods this server loads but clients must NOT get.",
					"# Client-only mods do not belong here - put those in unifiedmc/client/."));
		}
	}

	private static String sha1(Path file) throws IOException {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-1");
			byte[] buffer = new byte[1 << 20];
			try (var in = Files.newInputStream(file)) {
				for (int read; (read = in.read(buffer)) > 0; ) {
					digest.update(buffer, 0, read);
				}
			}
			StringBuilder hex = new StringBuilder();
			for (byte b : digest.digest()) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IOException("no SHA-1 in this JVM", e);   // cannot happen
		}
	}

	/**
	 * A name that addresses a file, never one that builds a path.
	 *
	 * The caller is on the network. Anything with a separator, a parent reference or a drive
	 * letter is refused before it can reach the filesystem at all.
	 */
	static boolean isPlainName(String name) {
		return name != null
				&& !name.isEmpty()
				&& name.length() <= 200
				&& name.indexOf('/') < 0
				&& name.indexOf('\\') < 0
				&& name.indexOf('\0') < 0
				&& name.indexOf(':') < 0
				&& !name.startsWith(".")
				// a newline would come through quote() unescaped and make the manifest invalid
				// json - which breaks sync for every client, not just for whoever sent it
				&& name.codePoints().noneMatch(Character::isISOControl);
	}

	/** The same, for the one place that may only ever be handed a mod: /admin/upload. */
	static boolean isPlainFileName(String name) {
		return isPlainName(name) && name.endsWith(".jar");
	}

	/** Which directory a request may write to. Never mods/ - that is what a restart is for. */
	private static Path adminTarget(String area, String name) {
		Path root = switch (area) {
			case "client" -> CLIENT_MODS;
			case "shared" -> Path.of("unifiedmc/staged");
			default -> null;
		};
		return root == null ? null : root.resolve(name);
	}

	/** Re-read the directories and rebuild the manifest. Changes nothing on disk. */
	private static Map<String, String> parseQuery(String raw) {
		Map<String, String> values = new HashMap<>();
		if (raw == null) {
			return values;
		}
		for (String pair : raw.split("&")) {
			int split = pair.indexOf('=');
			if (split > 0) {
				values.put(
						java.net.URLDecoder.decode(pair.substring(0, split), StandardCharsets.UTF_8),
						java.net.URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8));
			}
		}
		return values;
	}

	private static String sha1(byte[] data) throws IOException {
		try {
			StringBuilder hex = new StringBuilder();
			for (byte b : MessageDigest.getInstance("SHA-1").digest(data)) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IOException("no SHA-1 in this JVM", e);
		}
	}

	private static String quote(String value) {
		return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}

	/** Runnable without a server: {@code java -cp out dev.unifiedmc.server.UnifiedMcServer}. */
	public static void main(String[] args) {
		assert "1.21.1".equals(minecraftFor("21.1.247")) : minecraftFor("21.1.247");
		assert "1.21".equals(minecraftFor("21.0.167")) : minecraftFor("21.0.167");
		assert "1.20.4".equals(minecraftFor("20.4.100")) : minecraftFor("20.4.100");
		assert "\"a\\\"b\"".equals(quote("a\"b")) : quote("a\"b");
		assert isPrivate("create-common-1.toml.bak");
		assert isPrivate("jei/world/server/Minecraft Server/bookmarks.json");
		assert isPrivate("debug.LOG");
		assert !isPrivate("create-common.toml");
		assert !isPrivate("fancymenu/customization/main.txt");

		// a name addresses a file; it must never be able to build a path
		assert isPlainFileName("sodium.jar");
		assert !isPlainFileName("../../server.properties");
		assert !isPlainFileName("sub/dir.jar");
		assert !isPlainFileName("sub\\dir.jar");
		assert !isPlainFileName("C:evil.jar");
		assert !isPlainFileName(".hidden.jar");
		assert !isPlainFileName("notajar.txt");
		assert !isPlainFileName("");
		assert !isPlainFileName(null);
		// a raw newline survives quote() and turns the manifest into invalid json, which breaks
		// syncing for every client on the server rather than only for whoever sent it
		assert !isPlainFileName("evil\n.jar");
		assert !isPlainFileName("evil\r.jar");
		assert !isPlainFileName("evil\u0000.jar");
		// and a real jar keeps every character real jars have
		assert isPlainFileName("Xaero's Minimap [1.21.1].jar");
		assert isPlainFileName("journeymap-neoforge-1.21.1-6.0.0.jar");

		// server-only.txt has to be able to hold back a directory: an exact match cannot, and
		// a directory of secrets is exactly what a modded config/ looks like
		Set<String> skip = Set.of("dcintegration/", "ftbbackups2");
		assert held(skip, "dcintegration/config.toml");
		assert held(skip, "dcintegration");
		assert held(skip, "ftbbackups2/token.txt");
		assert !held(skip, "dcintegrations-other/x.toml");
		assert !held(skip, "create-common.toml");
		assert !held(Set.of(), "anything");

		// Telling the two protocols apart is the one thing that must never be wrong: a false
		// positive breaks every join, a false negative breaks every download.
		assert PortSharing.looksLikeHttp("GET /unifiedmc.json HTTP/1.1".getBytes());
		assert PortSharing.looksLikeHttp("POST /admin/upload".getBytes());
		assert PortSharing.looksLikeHttp("HEAD /x".getBytes());
		// a handshake: VarInt length, packet id 0x00, protocol version, then the host
		assert !PortSharing.looksLikeHttp(new byte[] {0x10, 0x00, (byte) 0xf7, 0x05});
		assert !PortSharing.looksLikeHttp(new byte[] {0x01, 0x00, 0x00, 0x00});
		// a legacy ping starts 0xFE 0x01
		assert !PortSharing.looksLikeHttp(new byte[] {(byte) 0xfe, 0x01, 0x00, 0x00});
		assert !PortSharing.looksLikeHttp(new byte[] {0x47});   // too short to decide
		assert !PortSharing.looksLikeHttp(new byte[0]);

		// the zip and resource pack names the new categories publish, held to the same rules
		assert isPlainName("Nice Pack.zip");
		assert !isPlainName("../world/level.dat");
		assert !isPlainName("sub/pack.zip");
		assert !isPlainName("evil\n.zip");
		assert !isPlainName(".hidden");
		assert !isPlainName(null);
		assert !isPlainFileName("pack.zip");   // /admin/upload still takes jars only
		assert "world/datapacks".equals(worldDatapacks().toString().replace('\\', '/'))
				: worldDatapacks();

		checkZipping();
		System.out.println("self-check ok");
	}

	/** A directory has to zip to the same bytes every scan, or clients re-download it forever. */
	private static void checkZipping() {
		Path root = null;
		try {
			root = Files.createTempDirectory("unifiedmc-selfcheck");
			Path pack = Files.createDirectories(root.resolve("Nice Pack/data/x/recipe"));
			Files.writeString(root.resolve("Nice Pack/pack.mcmeta"), "{\"pack\":{}}");
			Files.writeString(pack.resolve("a.json"), "{}");
			Path source = root.resolve("Nice Pack");

			Path first = zipped(source, root.resolve("one"));
			Path second = zipped(source, root.resolve("two"));
			assert first.getFileName().equals(second.getFileName()) : first + " vs " + second;
			assert first.getFileName().toString().length() == 44 : first;   // 40 hex + ".zip"
			try (var zip = new java.util.zip.ZipFile(first.toFile())) {
				// relative entries, forward slashes: what the client unpacks must land inside
				// the datapack, not somewhere it names itself
				assert zip.getEntry("pack.mcmeta") != null;
				assert zip.getEntry("data/x/recipe/a.json") != null;
				assert zip.size() == 2 : zip.size();
			}
		} catch (IOException e) {
			throw new AssertionError(e);
		} finally {
			if (root != null) {
				try (Stream<Path> walk = Files.walk(root)) {
					for (Path file : (Iterable<Path>) walk
							.sorted(java.util.Comparator.reverseOrder())::iterator) {
						Files.deleteIfExists(file);
					}
				} catch (IOException ignored) {
					// a leftover temp directory is the operating system's problem, not ours
				}
			}
		}
	}
}
