package io.homeassistant.devi.mqtt.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.rmi.RemoteException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.github.sonic_amiga.opensdg.java.GridConnection;
import io.github.sonic_amiga.opensdg.java.PairingConnection;
import io.github.sonic_amiga.opensdg.java.PeerConnection;
import io.github.sonic_amiga.opensdg.java.SDG;
import io.homeassistant.binding.danfoss.internal.GridConnectionKeeper;
import io.homeassistant.binding.danfoss.internal.Thermostat;
import io.homeassistant.binding.danfoss.internal.protocol.DominionConfiguration;

/**
 * The pairing tool, run from the add-on container (config.sh, working directory /config):
 * <ul>
 * <li>no argument: pairs with the phone app (OTP), writes devi_config.json;</li>
 * <li>--verify: checks devi_config.json (the key is the paired identity, every thermostat answers
 * with its serial number) and fills in the missing serial numbers;</li>
 * <li>--self-check: loads what pairing needs, offline (used by the image smoke test).</li>
 * </ul>
 * Exit status: 0 on success, 1 on failure, 3 when some thermostats did not answer.
 */
public class DiscoveryService {

    private static final Logger logger = LoggerFactory.getLogger(DiscoveryService.class);

    static final Path CONFIG = Path.of("devi_config.json");
    // Exists while pairing runs: the add-on's run script waits for it to disappear, otherwise it
    // would start the bridge on the identity saved before the serial numbers are known
    private static final Path PAIRING_MARKER = Path.of("/tmp/devismart-pairing");
    private static final int MAX_OTP_ATTEMPTS = 10;
    private static final long PAIRING_TIMEOUT_S = 60;
    private static final long SERIALS_TIMEOUT_S = 180;
    private static final long THERMOSTAT_START_INTERVAL_MS = 2_000;

    private static final int EXIT_OK = 0;
    private static final int EXIT_FAILED = 1;
    private static final int EXIT_PARTIAL = 3;

    private static final Scanner input = new Scanner(System.in);

    public static void main(String[] args) {
        int status;
        try {
            if (args.length == 1 && args[0].equals("--self-check")) {
                status = selfCheck();
            } else if (args.length == 1 && args[0].equals("--verify")) {
                status = verify();
            } else if (args.length == 0) {
                status = pair();
            } else {
                System.out.println("Usage: /config.sh [--verify | --self-check]");
                status = EXIT_FAILED;
            }
        } catch (IOException e) {
            System.out.println("Error: " + e.getMessage());
            status = EXIT_FAILED;
        } catch (Throwable e) {
            logger.error("Failed", e);
            status = EXIT_FAILED;
        }
        // opensdg's threads would keep the process alive
        System.exit(status);
    }

    private static String ask(String prompt) throws IOException {
        System.out.print(prompt);
        System.out.flush();
        if (!input.hasNextLine()) {
            throw new IOException("no input: run it with docker exec -it");
        }
        return input.nextLine().trim();
    }

    // ---- Pairing

    private static int pair() throws Exception {
        System.out.println("To configure thermostat's access. Download / open Devi application.");
        System.out.println("Go to settings -> Share Home -> OTP code will be generated. Enter this code, when requested.");
        System.out.println("For some reasons, first OTP code usually fails. Click back in mobile app and enter new code.");
        System.out.println("Try entering OTP few times.");

        String defaultUsername = "ha-user";
        String answer = ask("Enter username (press Enter to use default [" + defaultUsername + "]): ");
        String userName = answer.isEmpty() ? defaultUsername : answer;

        // The bridge's identity on the grid: a new key pair, saved in devi_config.json
        String privateKey = HexFormat.of().withUpperCase().formatHex(SDG.createPrivateKey());
        GridConnectionKeeper.UpdatePrivateKey(privateKey);
        // One user for the whole run: the grid connection is not closed between the steps
        GridConnectionKeeper.AddUser();
        try {
            GridConnection grid = GridConnectionKeeper.getConnection();
            byte[] myPeerId = grid.getMyPeerId();
            if (myPeerId == null) {
                System.out.println("Could not get this bridge's identity from the grid");
                return EXIT_FAILED;
            }
            String peerId = SDG.bin2hex(myPeerId);
            System.out.println("Home data, publicKey: " + peerId);
            System.out.println("Home data, userName: " + userName);

            DominionConfiguration.Response house = receiveHouse(userName, peerId);
            if (house == null) {
                return EXIT_FAILED;
            }
            System.out.println("Received house: " + house.houseName);

            // Also removed if the tool is interrupted (shutdown hook)
            // Holds the tool's PID: the run script ignores a marker left by a killed tool
            Files.writeString(PAIRING_MARKER, String.valueOf(ProcessHandle.current().pid()));
            PAIRING_MARKER.toFile().deleteOnExit();
            try {
                // Saved at once: losing the key now would mean pairing again, with a new OTP
                Map<String, String> serials = new ConcurrentHashMap<>();
                PairingSupport.write(CONFIG, PairingSupport.buildConfig(privateKey, peerId, userName, house, serials));
                System.out.println("Identity saved in /config/devi_config.json");

                List<String> peers = new ArrayList<>();
                if (house.rooms != null) {
                    for (DominionConfiguration.Room room : house.rooms) {
                        System.out.println("Received DeviSmart thing: " + room.peerId + " " + room.roomName);
                        peers.add(room.peerId);
                    }
                }
                collectSerials(peers, serials);
                PairingSupport.write(CONFIG, PairingSupport.buildConfig(privateKey, peerId, userName, house, serials));
                return report(peers, serials);
            } finally {
                Files.deleteIfExists(PAIRING_MARKER);
            }
        } finally {
            GridConnectionKeeper.RemoveUser();
        }
    }

    /** Pairs with the phone app and receives the house configuration; null after too many attempts. */
    private static DominionConfiguration.Response receiveHouse(String userName, String peerId) throws Exception {
        ExecutorService pairing = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "pairing");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (int attempt = 1; attempt <= MAX_OTP_ATTEMPTS; attempt++) {
                String otp = PairingSupport.otpDigits(ask("Enter OTP: "));
                if (otp == null) {
                    System.out.println("The OTP is the code shown in the app (Settings > Share house)");
                    continue;
                }
                // A fresh grid connection (reconnected if it dropped meanwhile) and pairing object
                GridConnection grid = GridConnectionKeeper.getConnection();
                PairingConnection connection = new PairingConnection();
                Future<?> paired = pairing.submit(() -> {
                    connection.pairWithRemote(grid, otp);
                    return null;
                });
                try {
                    paired.get(PAIRING_TIMEOUT_S, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    connection.close();
                    if (e.getCause() instanceof RemoteException) {
                        System.out.println("Connection refused by the app; likely a wrong or expired OTP: generate "
                                + "a new one");
                    } else {
                        System.out.println("Pairing failed: " + e.getCause() + "; generate a new OTP");
                    }
                    continue;
                } catch (TimeoutException e) {
                    paired.cancel(true);
                    connection.close();
                    System.out.println("No answer within " + PAIRING_TIMEOUT_S + " s; generate a new OTP");
                    continue;
                }

                byte[] phoneId = connection.getPeerId();
                connection.close();
                try {
                    return receiveConfiguration(grid, phoneId, userName, peerId);
                } catch (IOException | ExecutionException | TimeoutException e) {
                    System.out.println("Failed to receive the house configuration: " + e + "; generate a new OTP");
                }
            }
            System.out.println("Giving up after " + MAX_OTP_ATTEMPTS + " attempts");
            return null;
        } finally {
            pairing.shutdownNow();
        }
    }

    private static DominionConfiguration.Response receiveConfiguration(GridConnection grid, byte[] phoneId,
            String userName, String peerId) throws Exception {
        PeerConnection cfg = new PeerConnection();
        try {
            cfg.connectToRemote(grid, phoneId, "dominion-configuration-1.0");
            DominionConfiguration.Request request = new DominionConfiguration.Request(userName, peerId);
            cfg.sendData(new Gson().toJson(request).getBytes(StandardCharsets.UTF_8));

            PairingSupport.Reassembler reassembler = new PairingSupport.Reassembler();
            boolean complete;
            do {
                InputStream chunk = cfg.receiveData();
                complete = reassembler.add(chunk == null ? null : chunk.readAllBytes());
            } while (!complete);
            return PairingSupport.parseHouse(reassembler.text());
        } finally {
            cfg.close();
        }
    }

    /** Connects to each thermostat to read its serial number, within an overall timeout. */
    private static void collectSerials(List<String> peers, Map<String, String> serials) {
        System.out.println("Querying thermostat serial numbers (up to " + SERIALS_TIMEOUT_S + " s)");
        Map<String, Thermostat> thermostats = new LinkedHashMap<>();
        List<CompletableFuture<Void>> answers = new ArrayList<>();
        for (String peer : peers) {
            if (serials.containsKey(peer)) {
                continue;
            }
            CompletableFuture<Void> answered = new CompletableFuture<>();
            answers.add(answered);
            Thermostat thermostat = new Thermostat(peer, peer, 0, (key, value) -> {
                if (key.equals("sys_serial_number") && serials.putIfAbsent(peer, value) == null) {
                    System.out.println("Thermostat " + peer + ": serial number " + value);
                    answered.complete(null);
                }
            });
            thermostats.put(peer, thermostat);
            thermostat.start();
            sleep(THERMOSTAT_START_INTERVAL_MS);
        }
        try {
            CompletableFuture.allOf(answers.toArray(new CompletableFuture[0])).get(SERIALS_TIMEOUT_S,
                    TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException e) {
            // Reported below
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thermostats.values().forEach(Thermostat::stop);
    }

    private static int report(List<String> peers, Map<String, String> serials) {
        List<String> missing = peers.stream().filter(p -> !serials.containsKey(p)).toList();
        if (missing.isEmpty()) {
            System.out.println("Configuration complete. devi_config.json is generated");
            return EXIT_OK;
        }
        System.out.println("No answer from " + missing.size() + " thermostat(s): " + missing);
        System.out.println("devi_config.json is saved without them. Once they are reachable in the app, run");
        System.out.println("  /config.sh --verify");
        System.out.println("to add them, then restart the add-on.");
        return EXIT_PARTIAL;
    }

    // ---- Verification

    private static int verify() throws Exception {
        if (!Files.exists(CONFIG)) {
            System.out.println("No devi_config.json in /config: pair first");
            return EXIT_FAILED;
        }
        JsonObject config = JsonParser.parseString(Files.readString(CONFIG, StandardCharsets.UTF_8)).getAsJsonObject();
        System.out.println("Note: the add-on uses the same identity, it may reconnect once meanwhile");

        GridConnectionKeeper.UpdatePrivateKey(config.get("privateKey").getAsString());
        GridConnectionKeeper.AddUser();
        try {
            byte[] myPeerId = GridConnectionKeeper.getConnection().getMyPeerId();
            String peerId = myPeerId == null ? null : SDG.bin2hex(myPeerId);
            boolean identityOk = peerId != null && config.has("peerId")
                    && peerId.equalsIgnoreCase(config.get("peerId").getAsString());
            System.out.println("Identity: " + (identityOk ? "OK" : "MISMATCH (grid says " + peerId + ")"));

            List<String> peers = new ArrayList<>();
            Map<String, String> stored = new LinkedHashMap<>();
            for (JsonElement room : config.getAsJsonArray("rooms")) {
                JsonObject r = room.getAsJsonObject();
                String peer = r.get("devicePeerID").getAsString();
                peers.add(peer);
                if (r.has("serialNumber") && !r.get("serialNumber").isJsonNull()) {
                    stored.put(peer, r.get("serialNumber").getAsString());
                }
            }
            Map<String, String> serials = new ConcurrentHashMap<>();
            collectSerials(peers, serials);

            boolean ok = identityOk;
            boolean changed = false;
            for (JsonElement room : config.getAsJsonArray("rooms")) {
                JsonObject r = room.getAsJsonObject();
                String peer = r.get("devicePeerID").getAsString();
                String name = r.has("name") ? r.get("name").getAsString() : peer;
                String answered = serials.get(peer);
                String known = stored.get(peer);
                if (answered == null) {
                    System.out.println(name + ": no answer" + (known == null ? " (no serial number yet)" : ""));
                    ok = false;
                } else if (known == null) {
                    System.out.println(name + ": serial number " + answered + " added");
                    r.addProperty("serialNumber", answered);
                    changed = true;
                } else if (!known.equals(answered)) {
                    System.out.println(name + ": MISMATCH, stored " + known + ", thermostat says " + answered);
                    ok = false;
                } else {
                    System.out.println(name + ": OK (" + known + ")");
                }
            }
            if (changed) {
                PairingSupport.write(CONFIG, config);
                System.out.println("devi_config.json updated (previous version in devi_config.json.bak): restart "
                        + "the add-on");
            }
            return ok ? EXIT_OK : EXIT_PARTIAL;
        } finally {
            GridConnectionKeeper.RemoveUser();
        }
    }

    // ---- Self-check

    /** Exercises what pairing needs without the cloud: the Java runtime has every module it uses. */
    private static int selfCheck() throws Exception {
        byte[] key = SDG.createPrivateKey();
        if (SDG.calcPublicKey(key).length != 32) {
            throw new IllegalStateException("unexpected public key");
        }
        new PairingConnection().close();
        PairingSupport.parseHouse("{\"houseName\": \"Self-check\", \"rooms\": [{\"roomName\": \"Room\", \"peerId\": \"0\"}]}");
        new RemoteException("self-check");
        Path dir = Files.createTempDirectory("self-check");
        PairingSupport.write(dir.resolve("devi_config.json"), new JsonObject());
        System.out.println("Self-check OK");
        return EXIT_OK;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
