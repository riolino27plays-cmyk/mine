package es.riolno.automine;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.HashSet;
import java.util.Set;

public class AutoMine implements ClientModInitializer {
    private static final int RADIO = 80;
    private static final float GIRO = 8f;         // maximo de grados por tick
    private static final float SUAVIZADO = 0.25f;

    private enum Modo { ESPIRAL, RESTOS, BAJAR }

    private KeyMapping tecla;
    private boolean activo = false;
    private Modo modo = Modo.ESPIRAL;
    private float rumbo;          // direccion de la linea actual (0, 90, 180, 270)
    private float lado;           // +90 gira a la derecha, -90 a la izquierda, 0 sin decidir
    private float alturaBase;
    private int capaY;            // altura de los pies en la capa actual
    private BlockPos resto;
    private int atascado;
    private float velYaw, velPitch;
    private final Set<Long> recorrido = new HashSet<>();
    private final Set<BlockPos> imposibles = new HashSet<>();

    @Override
    public void onInitializeClient() {
        tecla = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "AutoMine on/off", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_O, KeyMapping.Category.MISC));
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft mc) {
        while (tecla.consumeClick()) {
            activo = !activo;
            soltar(mc);
            if (activo && mc.player != null) empezar(mc.player);
            if (mc.player != null) estado(mc.player, activo ? "ON" : "OFF");
        }
        if (!activo) return;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.screen != null) {
            soltar(mc);
            return;
        }
        if (p.isDeadOrDying()) {
            activo = false;
            soltar(mc);
            return;
        }

        switch (modo) {
            case ESPIRAL -> espiral(mc, p);
            case RESTOS -> restos(mc, p);
            case BAJAR -> bajar(mc, p);
        }
    }

    private void empezar(LocalPlayer p) {
        modo = Modo.ESPIRAL;
        rumbo = Math.round(p.getYRot() / 90f) * 90f;
        alturaBase = p.getXRot();
        capaY = p.blockPosition().getY();
        lado = 0;
        resto = null;
        velYaw = velPitch = 0;
        recorrido.clear();
        imposibles.clear();
    }

    private void espiral(Minecraft mc, LocalPlayer p) {
        BlockPos yo = p.blockPosition();
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                recorrido.add(columna(yo.getX() + x, yo.getZ() + z));
            }
        }

        if (!libre(mc, yo, rumbo)) {
            if (lado == 0) {
                if (libre(mc, yo, rumbo + 90)) lado = 90;
                else if (libre(mc, yo, rumbo - 90)) lado = -90;
            }
            if (lado != 0 && libre(mc, yo, rumbo + lado)) {
                rumbo += lado;
            } else {
                modo = Modo.RESTOS;
                soltar(mc);
                return;
            }
        }

        // Apuntar 4 bloques por delante, por el centro de la linea
        Vec3 dir = direccion(rumbo);
        double x = Math.abs(dir.x) > 0.5 ? p.getX() + dir.x * 4 : yo.getX() + 0.5;
        double z = Math.abs(dir.z) > 0.5 ? p.getZ() + dir.z * 4 : yo.getZ() + 0.5;
        float yaw = yawHacia(p, x, z);
        girar(p, yaw, alturaBase);
        correr(mc, mirandoHacia(p, yaw));
        estado(p, "espiral, manten el clic");
    }

    /** La linea sigue si dos bloques por delante hay mina sin recorrer y suelo. */
    private boolean libre(Minecraft mc, BlockPos yo, float haciaYaw) {
        Vec3 dir = direccion(haciaYaw);
        int dx = (int) Math.round(dir.x);
        int dz = (int) Math.round(dir.z);
        BlockPos delante = yo.offset(dx * 2, 0, dz * 2);
        if (recorrido.contains(columna(delante.getX(), delante.getZ()))) return false;
        for (int i = 1; i <= 2; i++) {
            BlockState s = mc.level.getBlockState(yo.offset(dx * i, 1, dz * i));
            if (!s.isAir() && !esMina(s)) return false;   // bedrock o borde
        }
        return !mc.level.getBlockState(delante.below()).isAir();
    }

    /** Recoge las tiras que la espiral haya dejado en esta capa. */
    private void restos(Minecraft mc, LocalPlayer p) {
        if (resto == null || !esMina(mc.level.getBlockState(resto))) {
            resto = buscarResto(mc, p);
            atascado = 0;
            if (resto == null) {
                modo = Modo.BAJAR;
                soltar(mc);
                return;
            }
        }
        atascado = p.horizontalCollision ? atascado + 1 : 0;
        if (atascado > 30) {
            imposibles.add(resto);
            resto = null;
            return;
        }
        float yaw = yawHacia(p, resto.getX() + 0.5, resto.getZ() + 0.5);
        girar(p, yaw, alturaBase);
        correr(mc, mirandoHacia(p, yaw));
        estado(p, "recogiendo restos");
    }

    private BlockPos buscarResto(Minecraft mc, LocalPlayer p) {
        BlockPos centro = new BlockPos(p.blockPosition().getX(), capaY + 1, p.blockPosition().getZ());
        BlockPos mejor = null;
        double mejorDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(
                centro.offset(-RADIO, 0, -RADIO), centro.offset(RADIO, 0, RADIO))) {
            double dist = pos.distSqr(centro);
            if (dist >= mejorDist || imposibles.contains(pos)) continue;
            if (esMina(mc.level.getBlockState(pos))) {
                mejorDist = dist;
                mejor = pos.immutable();
            }
        }
        return mejor;
    }

    /** Mira abajo hasta haber bajado 3 bloques, el alto del pico. */
    private void bajar(Minecraft mc, LocalPlayer p) {
        correr(mc, false);
        BlockPos yo = p.blockPosition();
        if (p.onGround() && yo.getY() <= capaY - 3) {
            capaY = yo.getY();
            lado = 0;
            recorrido.clear();
            imposibles.clear();
            modo = Modo.ESPIRAL;
            return;
        }
        BlockState abajo = mc.level.getBlockState(yo.below());
        if (p.onGround() && !abajo.isAir() && !esMina(abajo)) {
            activo = false;
            soltar(mc);
            estado(p, "OFF, fin de la mina");
            return;
        }
        girar(p, p.getYRot(), 90f);
        estado(p, "bajando, manten el clic");
    }

    private static boolean esMina(BlockState s) {
        return s.is(BlockTags.COAL_ORES) || s.is(BlockTags.IRON_ORES) || s.is(BlockTags.COPPER_ORES)
                || s.is(BlockTags.GOLD_ORES) || s.is(BlockTags.REDSTONE_ORES) || s.is(BlockTags.LAPIS_ORES)
                || s.is(BlockTags.DIAMOND_ORES) || s.is(BlockTags.EMERALD_ORES)
                || s.is(Blocks.NETHER_QUARTZ_ORE) || s.is(Blocks.ANCIENT_DEBRIS)
                || s.is(Blocks.COAL_BLOCK) || s.is(Blocks.IRON_BLOCK) || s.is(Blocks.GOLD_BLOCK)
                || s.is(Blocks.REDSTONE_BLOCK) || s.is(Blocks.LAPIS_BLOCK) || s.is(Blocks.DIAMOND_BLOCK)
                || s.is(Blocks.EMERALD_BLOCK) || s.is(Blocks.NETHERITE_BLOCK)
                || s.is(Blocks.STONE) || s.is(Blocks.COBBLESTONE);
    }

    private static long columna(int x, int z) {
        return BlockPos.asLong(x, 0, z);
    }

    private static Vec3 direccion(float yaw) {
        double rad = Math.toRadians(yaw);
        return new Vec3(-Math.sin(rad), 0, Math.cos(rad));
    }

    private static float yawHacia(LocalPlayer p, double x, double z) {
        return (float) Math.toDegrees(Math.atan2(z - p.getZ(), x - p.getX())) - 90f;
    }

    private static boolean mirandoHacia(LocalPlayer p, float yaw) {
        return Math.abs(Mth.wrapDegrees(yaw - p.getYRot())) < 20f;
    }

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

    private static void correr(Minecraft mc, boolean si) {
        mc.options.keyUp.setDown(si);
        mc.options.keySprint.setDown(si);
    }

    private static void soltar(Minecraft mc) {
        correr(mc, false);
    }

    private static void estado(LocalPlayer p, String texto) {
        p.displayClientMessage(Component.literal("AutoMine: " + texto), true);
    }
}
