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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class AutoMine implements ClientModInitializer {
    // Ajustes
    private static final int RADIO = 80;         // bloques en horizontal
    private static final float GIRO = 8f;        // maximo de grados por tick
    private static final float SUAVIZADO = 0.25f; // parte del giro que falta que avanza cada tick
    private static final int TIMEOUT = 600;      // ticks antes de rendirse con un bloque
    private static final int IGNORAR = 600;      // ticks que se ignora ese bloque

    private KeyMapping tecla;
    private boolean activo = false;
    private BlockPos objetivo;
    private int intentos = 0;
    private int atascado = 0;                    // ticks empujando contra un bloque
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
        // Cambio de mundo o teletransporte: esperar sin apagarse
        if (p == null || mc.level == null) {
            objetivo = null;
            soltar(mc);
            return;
        }
        if (p.isDeadOrDying()) {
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
            girar(p, yaw, alturaBase);
            intentos = 0; // mientras lo mira no se rinde
            atascado = 0;
            estado(p, "apuntando, pica");
        } else {
            girar(p, yaw, alturaBase);
            if (peligroDelante(mc, p) || hayBedrock(mc, p.getEyePosition(), Vec3.atCenterOf(objetivo))) {
                descartar(mc);
                return;
            }
            // Si choca contra algo, cambia de mineral en 1 segundo
            atascado = p.horizontalCollision ? atascado + 1 : 0;
            if (atascado > 20) {
                atascado = 0;
                descartar(mc);
                return;
            }
            estado(p, "andando");
            mc.options.keyUp.setDown(mirandoHacia(p, yaw));
        }
    }

    private static void estado(LocalPlayer p, String texto) {
        p.displayClientMessage(Component.literal("AutoMine: " + texto), true);
    }

    private static boolean mirandoHacia(LocalPlayer p, float yaw) {
        return Math.abs(Mth.wrapDegrees(yaw - p.getYRot())) < 15f;
    }

    /** No quedan minerales en la capa: mirar el bloque de debajo para que lo piques. */
    private void bajar(Minecraft mc, LocalPlayer p) {
        BlockPos abajo = p.blockPosition().below();
        if (!seguroBajar(mc, abajo)) {
            soltar(mc);
            estado(p, "esperando, no es seguro bajar");
            return;
        }
        Vec3 centro = Vec3.atCenterOf(abajo);
        double dx = centro.x - p.getX();
        double dz = centro.z - p.getZ();
        // Primero centrarse en el bloque, agachado para no pasarse
        if (dx * dx + dz * dz > 0.04) {
            mc.options.keyShift.setDown(true);
            float haciaCentro = yawHacia(p, centro);
            girar(p, haciaCentro, alturaBase);
            mc.options.keyUp.setDown(mirandoHacia(p, haciaCentro));
            estado(p, "centrandose para bajar");
            return;
        }
        mc.options.keyUp.setDown(false);
        mc.options.keyShift.setDown(false);
        girar(p, p.getYRot(), 90f);
        estado(p, "fila vacia, pica el de abajo");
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
    }

    /** El mineral mas cercano que se ve; nunca uno con bedrock por medio. */
    private BlockPos buscar(Minecraft mc, LocalPlayer p) {
        BlockPos centro = p.blockPosition();
        Vec3 ojos = p.getEyePosition();
        List<BlockPos> minerales = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(
                centro.offset(-RADIO, 1, -RADIO), centro.offset(RADIO, 1, RADIO))) {
            if (!ignorados.containsKey(pos) && esMineral(mc.level.getBlockState(pos))) {
                minerales.add(pos.immutable());
            }
        }
        minerales.sort(Comparator.comparingDouble(pos -> ojos.distanceToSqr(Vec3.atCenterOf(pos))));

        BlockPos tapado = null;
        int probados = 0;
        for (BlockPos pos : minerales) {
            if (hayBedrock(mc, ojos, Vec3.atCenterOf(pos))) continue;
            if (puntoVisible(mc, p, pos) != null) return pos;
            if (tapado == null) tapado = pos;
            if (++probados >= 200) break; // limite para que no de tirones
        }
        return tapado;
    }

    private static boolean hayBedrock(Minecraft mc, Vec3 desde, Vec3 hasta) {
        Vec3 paso = hasta.subtract(desde);
        int pasos = (int) (paso.length() * 4) + 1;
        for (int i = 1; i < pasos; i++) {
            BlockPos pos = BlockPos.containing(desde.add(paso.scale((double) i / pasos)));
            if (mc.level.getBlockState(pos).is(Blocks.BEDROCK)) return true;
        }
        return false;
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

    private float velYaw = 0;
    private float velPitch = 0;

    /** Acelera poco a poco y frena al acercarse. */
    private void girar(LocalPlayer p, float yaw, float pitch) {
        velYaw = suavizar(velYaw, Mth.wrapDegrees(yaw - p.getYRot()));
        velPitch = suavizar(velPitch, pitch - p.getXRot());
        p.setYRot(p.getYRot() + velYaw);
        p.setXRot(Mth.clamp(p.getXRot() + velPitch, -90f, 90f));
    }

    private static float suavizar(float velocidad, float falta) {
        float deseada = Mth.clamp(falta * SUAVIZADO, -GIRO, GIRO);
        return velocidad + (deseada - velocidad) * 0.4f;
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
