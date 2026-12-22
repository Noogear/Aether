package com.aether.gameplay.managedblock;

import com.aether.core.io.AtomicFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Package-private compact binary crash-recovery journal for temporary blocks, written atomically
 * via {@link AtomicFiles}.
 */
final class TempBlockJournal {

    private static final Logger LOGGER = LoggerFactory.getLogger(TempBlockJournal.class);
    private static final int MAGIC = 0x4154424A; // "ATBJ"
    private static final short VERSION = 1;

    record SavedBlock(UUID worldId, int x, int y, int z, String blockData) {}

    private TempBlockJournal() {}

    static void write(Path file, Collection<SavedBlock> entries) {
        if (entries.isEmpty()) {
            AtomicFiles.deleteQuietly(file);
            return;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(entries.size() * 64 + 16);
            try (DataOutputStream out = new DataOutputStream(baos)) {
                out.writeInt(MAGIC);
                out.writeShort(VERSION);
                out.writeInt(entries.size());
                for (SavedBlock b : entries) {
                    out.writeLong(b.worldId().getMostSignificantBits());
                    out.writeLong(b.worldId().getLeastSignificantBits());
                    out.writeInt(b.x());
                    out.writeInt(b.y());
                    out.writeInt(b.z());
                    out.writeUTF(b.blockData());
                }
            }
            AtomicFiles.writeAtomic(file, baos.toByteArray());
        } catch (IOException ex) {
            LOGGER.warn("Failed writing temporary block recovery journal {}", file, ex);
        }
    }

    static List<SavedBlock> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != MAGIC) return List.of();
                if (in.readShort() != VERSION) return List.of();
                int count = in.readInt();
                if (count <= 0 || count > 1_000_000) return List.of();
                List<SavedBlock> out = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    UUID worldId = new UUID(in.readLong(), in.readLong());
                    int x = in.readInt();
                    int y = in.readInt();
                    int z = in.readInt();
                    String data = in.readUTF();
                    out.add(new SavedBlock(worldId, x, y, z, data));
                }
                return out;
            }
        } catch (IOException ex) {
            LOGGER.warn("Failed reading temporary block recovery journal {}", file, ex);
            return List.of();
        }
    }
}
