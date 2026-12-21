package com.bloxbean.cardano.yaci.core.n2c.golden;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * A recorded N2C session (real Ogmios talking to a real cardano-node, captured by a mux proxy) as whole CBOR
 * messages. Each line of the resource is one mux segment {@code {"conn","dir","proto","ts","hex"}}, the hex being the
 * segment payload without its mux header. The payloads of one (connection, protocol, direction) are concatenated in
 * file order and cut on CBOR item boundaries, so a message that spans segments comes out whole.
 *
 * <p>An {@link Exchange} is one client message and everything the node sent after it until the client's next message:
 * usually one reply, none for MsgRelease/MsgDone, and for chain-sync a MsgAwaitReply followed, later, by the
 * MsgRollForward that ends the wait.
 */
public final class N2cTranscript {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** One message, as received. */
    public record Message(boolean clientToServer, byte[] bytes) {
    }

    /**
     * A client message and the node's answer. {@code response} is the concatenation of every server message that
     * followed it before the client spoke again (empty if none); {@link #responses()} gives them one by one.
     */
    public record Exchange(byte[] request, byte[] response) {
        public List<byte[]> responses() {
            return split(List.of(response));
        }
    }

    private record Key(int conn, int proto, boolean c2s) {
    }

    private record Event(int conn, int proto, boolean c2s) {
    }

    private final Map<Key, List<byte[]>> segments = new LinkedHashMap<>();
    private final Map<Key, List<byte[]>> messages = new LinkedHashMap<>();
    /** Per (connection, protocol), both directions in file order, to tell what followed what. */
    private final Map<Long, List<Message>> ordered = new LinkedHashMap<>();
    private final TreeSet<Integer> connections = new TreeSet<>();

    private N2cTranscript() {
    }

    /** Loads a classpath resource such as {@code /n2c/golden/node-11.0.1-preview/transcript.jsonl}. */
    public static N2cTranscript load(String resource) {
        N2cTranscript t = new N2cTranscript();
        try (InputStream in = N2cTranscript.class.getResourceAsStream(resource)) {
            if (in == null)
                throw new IllegalArgumentException("no such resource: " + resource);
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
            String line;
            List<Event> events = new ArrayList<>(); //one per segment, to replay the file order
            while ((line = reader.readLine()) != null) {
                if (line.isBlank())
                    continue;
                JsonNode n = JSON.readTree(line);
                Key key = new Key(n.get("conn").asInt(), n.get("proto").asInt(), "c2s".equals(n.get("dir").asText()));
                t.connections.add(key.conn());
                t.segments.computeIfAbsent(key, k -> new ArrayList<>()).add(HexUtil.decodeHexString(n.get("hex").asText()));
                events.add(new Event(key.conn(), key.proto(), key.c2s()));
            }
            t.segments.forEach((k, v) -> t.messages.put(k, split(v)));
            // Replay the file order, taking from each direction's reassembled messages as its segments complete one.
            Map<Key, Integer> nextMessage = new LinkedHashMap<>();
            Map<Key, int[]> segmentEnds = new LinkedHashMap<>();
            t.segments.forEach((k, segs) -> segmentEnds.put(k, messageCountAfterEachSegment(segs)));
            Map<Key, Integer> seen = new LinkedHashMap<>();
            for (Event e : events) {
                Key k = new Key(e.conn(), e.proto(), e.c2s());
                int segmentIndex = seen.merge(k, 1, Integer::sum) - 1;
                int upTo = segmentEnds.get(k)[segmentIndex];
                int from = nextMessage.getOrDefault(k, 0);
                for (int i = from; i < upTo; i++)
                    t.ordered.computeIfAbsent(pair(k.conn(), k.proto()), x -> new ArrayList<>())
                            .add(new Message(k.c2s(), t.messages.get(k).get(i)));
                nextMessage.put(k, upTo);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return t;
    }

    private static long pair(int conn, int proto) {
        return ((long) conn << 32) | proto;
    }

    /** Every connection that appears, ascending. */
    public List<Integer> connections() {
        return List.copyOf(connections);
    }

    /** The mini-protocols seen on a connection, ascending. */
    public List<Integer> protocols(int conn) {
        TreeSet<Integer> out = new TreeSet<>();
        segments.keySet().stream().filter(k -> k.conn() == conn).forEach(k -> out.add(k.proto()));
        return List.copyOf(out);
    }

    /** All messages one side sent on (conn, proto), in order. */
    public List<Message> messages(int conn, int proto, boolean clientToServer) {
        List<byte[]> all = messages.getOrDefault(new Key(conn, proto, clientToServer), List.of());
        List<Message> out = new ArrayList<>(all.size());
        for (byte[] b : all)
            out.add(new Message(clientToServer, b));
        return out;
    }

    /**
     * The client's messages on (conn, proto), each with the server messages that followed it before the client's
     * next one. Server messages before the client's first one (a reply to a request sent before the recording began)
     * belong to no exchange; read them with {@link #messages}.
     */
    public List<Exchange> exchanges(int conn, int proto) {
        List<Message> all = ordered.getOrDefault(pair(conn, proto), List.of());
        List<Exchange> out = new ArrayList<>();
        byte[] request = null;
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        for (Message m : all) {
            if (m.clientToServer()) {
                if (request != null)
                    out.add(new Exchange(request, response.toByteArray()));
                request = m.bytes();
                response.reset();
            } else if (request != null) {
                response.writeBytes(m.bytes());
            }
        }
        if (request != null)
            out.add(new Exchange(request, response.toByteArray()));
        return Collections.unmodifiableList(out);
    }

    /** How many recorded segments start or end inside a message (0 for this capture). */
    public int segmentsSpanningMessages() {
        int spanning = 0;
        for (List<byte[]> segs : segments.values())
            for (int i = 0; i < segs.size(); i++)
                if (!alignedAtEnd(segs, i)) //a segment ends inside a message
                    spanning++;
        return spanning;
    }

    private static boolean alignedAtEnd(List<byte[]> segs, int index) {
        byte[] prefix = concat(segs.subList(0, index + 1));
        int pos = 0;
        try {
            while (pos < prefix.length)
                pos = CborSpan.skip(prefix, pos, prefix.length);
        } catch (CborRuntimeException incomplete) {
            return false;
        }
        return pos == prefix.length;
    }

    /**
     * Cuts the concatenated segment payloads into CBOR messages. A message split over several segments is joined;
     * trailing bytes that are not a complete item are an error (a truncated capture).
     */
    public static List<byte[]> split(List<byte[]> segments) {
        byte[] all = concat(segments);
        List<byte[]> out = new ArrayList<>();
        int pos = 0;
        while (pos < all.length) {
            int end;
            try {
                end = CborSpan.skip(all, pos, all.length);
            } catch (CborRuntimeException e) {
                throw new IllegalStateException("incomplete CBOR item at byte " + pos + " of " + all.length, e);
            }
            out.add(Arrays.copyOfRange(all, pos, end));
            pos = end;
        }
        return out;
    }

    /** For each segment, how many whole messages the segments up to and including it complete. */
    private static int[] messageCountAfterEachSegment(List<byte[]> segs) {
        byte[] all = concat(segs);
        int[] out = new int[segs.size()];
        int pos = 0, count = 0, consumed = 0;
        for (int i = 0; i < segs.size(); i++) {
            consumed += segs.get(i).length;
            while (pos < consumed) {
                int end;
                try {
                    end = CborSpan.skip(all, pos, consumed);
                } catch (CborRuntimeException incomplete) {
                    break; //the rest arrives in a later segment
                }
                pos = end;
                count++;
            }
            out[i] = count;
        }
        return out;
    }

    private static byte[] concat(List<byte[]> parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        parts.forEach(out::writeBytes);
        return out.toByteArray();
    }
}
