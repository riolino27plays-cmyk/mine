package es.riolno.automine;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Map;

public class AutoMine implements ClientModInitializer {
    // Ajustes
    private static final int RADIO = 8;          // bloques en horizontal
    private static final float GIRO = 18f;       // grados por tick
    private static final int TIMEOUT = 200;      // ticks antes de rendirse con un bloque
    private static final int IGNORAR = 600;      // ticks que se ignora ese bloque

    private KeyMapping tecla;
    private boolean activo = false;
    private BlockPos objetivo;
    private int intentos = 0;
    private long reloj = 0;
    private float alturaBase = 0;                // altura de camara que tenias al activarlo
    private final Map<BlockPos, Long> ignorados = new HashMap<>();

    @Override
    public void onInitializeClient() {
        tecla = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "AutoMine on/off", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_O, KeyMapping.Category.MISC));
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft mc) {
        reloj++;
        while (tecla.consumeClick()) {
            activo = !activo;
            objetivo = null;
            ignorados.clear();
            soltar(mc);
            if (mc.player != null) {
                alturaBase = mc.player.getXRot();
                mc.player.displayClientMessage(Component.literal("AutoMine: " + (activo ? "ON" : "OFF")), true);
            }
        }
        if (!activo) return;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || p.isDeadOrDying()) {
            activo = false;
            soltar(mc);
            return;
        }
        // Con un menu o el chat abierto no hace nada
        if (mc.screen != null) {
            soltar(mc);
            return;
        }

        ignorados.values().removeIf(fin -> fin < reloj);

        // Cayendo o saltando: esperar a tocar suelo
        if (!p.onGround() && !p.isInWater()) {
            soltar(mc);
            return;
        }

        if (objetivo == null || !esMineral(mc.level.getBlockState(objetivo)) || !enCapa(p, objetivo)) {
            BlockPos nuevo = buscar(mc, p);
            if (nuevo == null) {
                objetivo = null;
                bajar(mc, p);
                return;
            }
            objetivo = nuevo;
            intentos = 0;
        }
        if (++intentos > TIMEOUT) {
            descartar(mc);
            return;
        }
        mc.options.keyShift.setDown(false);

        // Solo se gira a los lados: la altura es siempre la que pusiste
        float yaw = yawHacia(p, Vec3.atCenterOf(objetivo));
        boolean llega = llegaCon(mc, p, objetivo, alturaBase, yaw);
        if (!llega) {
            Vec3 punto = puntoVisible(mc, p, objetivo);
            if (punto != null) {
                float otro = yawHacia(p, punto);
                if (llegaCon(mc, p, objetivo, alturaBase, otro)) {
                    yaw = otro;
                    llega = true;
                }
            }
        }

        if (llega) {
            mc.options.keyUp.setDown(false);
            picar(mc, p, objetivo, yaw, alturaBase);
        } else {
            mc.options.keyAttack.setDown(false);
            girar(p, yaw, alturaBase);
            if (peligroDelante(mc, p)) {
                descartar(mc);
                return;
            }
            mc.options.keyUp.setDown(true);
        }
    }

    /** Solo pica con la camara ya quieta y apuntando al bloque, para no romper otros al girar. */
    private static void picar(Minecraft mc, LocalPlayer p, BlockPos pos, float yaw, float pitch) {
        boolean quieta = Math.abs(Mth.wrapDegrees(yaw - p.getYRot())) < 2f
                && Math.abs(pitch - p.getXRot()) < 2f;
        if (quieta && apunta(mc, pos)) {
            mc.options.keyAttack.setDown(true);
        } else {
            mc.options.keyAttack.setDown(false);
            girar(p, yaw, pitch);
        }
    }

    /** No quedan minerales en la capa: picar el bloque de debajo. */
    private void bajar(Minecraft mc, LocalPlayer p) {
        BlockPos abajo = p.blockPosition().below();
        if (!seguroBajar(mc, abajo)) {
            activo = false;
            soltar(mc);
            p.displayClientMessage(Component.literal("AutoMine: OFF, no es seguro bajar"), true);
            return;
        }
        Vec3 centro = Vec3.atCenterOf(abajo);
        double dx = centro.x - p.getX();
        double dz = centro.z - p.getZ();
        // Primero centrarse en el bloque, agachado para no pasarse
        if (dx * dx + dz * dz > 0.04) {
            mc.options.keyAttack.setDown(false);
            mc.options.keyShift.setDown(true);
            girar(p, yawHacia(p, centro), alturaBase);
            mc.options.keyUp.setDown(true);
            return;
        }
        mc.options.keyUp.setDown(false);
        mc.options.keyShift.setDown(false);
        picar(mc, p, abajo, p.getYRot(), 90f);
    }

    private static boolean seguroBajar(Minecraft mc, BlockPos abajo) {
        if (mc.level.getBlockState(abajo).getDestroySpeed(mc.level, abajo) < 0) return false; // bedrock
        for (Direction d : Direction.values()) {
            if (esLava(mc, abajo.relative(d))) return false;
        }
        for (int i = 1; i <= 3; i++) {
            BlockPos pos = abajo.below(i);
            if (esLava(mc, pos)) return false;
            if (!mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty()) return true;
        }
        return false;
    }

    private static boolean esLava(Minecraft mc, BlockPos pos) {
        FluidState fluido = mc.level.getFluidState(pos);
        return !fluido.isEmpty() && fluido.createLegacyBlock().is(Blocks.LAVA);
    }

    private static boolean apunta(Minecraft mc, BlockPos pos) {
        return mc.hitResult instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK
                && hit.getBlockPos().equals(pos);
    }

    /** La capa es solo la fila que esta a la altura de los ojos. */
    private static boolean enCapa(LocalPlayer p, BlockPos pos) {
        int dy = pos.getY() - p.blockPosition().getY();
        return dy == 1;
    }

    private static boolean llegaCon(Minecraft mc, LocalPlayer p, BlockPos pos, float pitch, float yaw) {
        Vec3 ojos = p.getEyePosition();
        Vec3 fin = ojos.add(Vec3.directionFromRotation(pitch, yaw).scale(p.blockInteractionRange() - 0.3));
        BlockHitResult hit = mc.level.clip(new ClipContext(
                ojos, fin, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos);
    }

    private void descartar(Minecraft mc) {
        ignorados.put(objetivo, reloj + IGNORAR);
        objetivo = null;
        soltar(mc);
    }

    private static void soltar(Minecraft mc) {
        mc.options.keyUp.setDown(false);
        mc.options.keyShift.setDown(false);
        mc.options.keyAttack.setDown(false);
    }

    /** El mineral mas cercano, dando preferencia a los que ya se ven. */
    private BlockPos buscar(Minecraft mc, LocalPlayer p) {
        BlockPos centro = p.blockPosition();
        Vec3 ojos = p.getEyePosition();
        BlockPos mejor = null;
        double mejorCoste = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(
                centro.offset(-RADIO, 1, -RADIO), centro.offset(RADIO, 1, RADIO))) {
            if (ignorados.containsKey(pos) || !esMineral(mc.level.getBlockState(pos))) continue;
            double coste = ojos.distanceTo(Vec3.atCenterOf(pos));
            if (puntoVisible(mc, p, pos) == null) coste += 100;
            if (coste < mejorCoste) {
                mejorCoste = coste;
                mejor = pos.immutable();
            }
        }
        return mejor;
    }

    private static boolean esMineral(BlockState s) {
        return s.is(BlockTags.COAL_ORES) || s.is(BlockTags.IRON_ORES) || s.is(BlockTags.COPPER_ORES)
                || s.is(BlockTags.GOLD_ORES) || s.is(BlockTags.REDSTONE_ORES) || s.is(BlockTags.LAPIS_ORES)
                || s.is(BlockTags.DIAMOND_ORES) || s.is(BlockTags.EMERALD_ORES)
                || s.is(Blocks.NETHER_QUARTZ_ORE) || s.is(Blocks.ANCIENT_DEBRIS);
    }

    /** Un punto de alguna cara del bloque sin nada en medio, o null. */
    private static Vec3 puntoVisible(Minecraft mc, LocalPlayer p, BlockPos pos) {
        Vec3 ojos = p.getEyePosition();
        Vec3 centro = Vec3.atCenterOf(pos);
        Vec3 mejor = null;
        for (Direction d : Direction.values()) {
            Vec3 punto = centro.add(d.getStepX() * 0.45, d.getStepY() * 0.45, d.getStepZ() * 0.45);
            BlockHitResult hit = mc.level.clip(new ClipContext(
                    ojos, punto, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
            boolean libre = hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(pos);
            if (libre && (mejor == null || ojos.distanceToSqr(punto) < ojos.distanceToSqr(mejor))) {
                mejor = punto;
            }
        }
        return mejor;
    }

    private static float yawHacia(LocalPlayer p, Vec3 destino) {
        Vec3 d = destino.subtract(p.getEyePosition());
        return (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f;
    }

    private static float pitchHacia(LocalPlayer p, Vec3 destino) {
        Vec3 d = destino.subtract(p.getEyePosition());
        return (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
    }

    private static void girar(LocalPlayer p, float yaw, float pitch) {
        p.setYRot(p.getYRot() + Mth.clamp(Mth.wrapDegrees(yaw - p.getYRot()), -GIRO, GIRO));
        p.setXRot(p.getXRot() + Mth.clamp(pitch - p.getXRot(), -GIRO, GIRO));
    }

    /** Lava o caida de mas de 3 bloques justo delante. */
    private static boolean peligroDelante(Minecraft mc, LocalPlayer p) {
        double rad = Math.toRadians(p.getYRot());
        BlockPos delante = BlockPos.containing(p.getX() - Math.sin(rad), p.getY(), p.getZ() + Math.cos(rad));
        for (int dy = 1; dy >= -3; dy--) {
            BlockPos pos = delante.offset(0, dy, 0);
            FluidState fluido = mc.level.getFluidState(pos);
            if (!fluido.isEmpty() && fluido.createLegacyBlock().is(Blocks.LAVA)) return true;
            if (dy <= 0 && !mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty()) return false;
        }
        return true;
    }
}
