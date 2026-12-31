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
    private static final int ANTES = 2;           // bloques de margen para parar ante madera, escaleras...
    private static final float GIRO = 8f;         // maximo de grados por tick
    private static final float SUAVIZADO = 0.25f;

    private enum Modo { LINEA, GIRO, BAJAR }

    private KeyMapping tecla;
    private boolean activo = false;
    private Modo modo = Modo.LINEA;
    private float rumbo;          // direccion de la linea actual (0, 90, 180, 270)
    private float alturaBase;
    private int capaY;            // altura de los pies en la capa actual
    private int chocando;         // ticks seguidos contra un bloque
    private float velYaw, velPitch;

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
            case LINEA -> linea(mc, p);
            case GIRO -> elegirRumbo(mc, p);
            case BAJAR -> bajar(mc, p);
        }
    }

    private void empezar(LocalPlayer p) {
        modo = Modo.LINEA;
        rumbo = Math.round(p.getYRot() / 90f) * 90f;
        alturaBase = p.getXRot();
        capaY = p.blockPosition().getY();
        velYaw = velPitch = 0;
    }

    /** Corre recto, sin desviarse, hasta tener delante madera, escaleras, bedrock, etc. */
    private void linea(Minecraft mc, LocalPlayer p) {
        if (hayPared(mc, p, rumbo)) {
            soltar(mc); // para en el mismo tick
            modo = Modo.GIRO;
            return;
        }
        girar(p, rumbo, alturaBase);
        correr(mc, mirandoHacia(p, rumbo));
        estado(p, "en linea, manten el clic");
    }

    /** Hay algo que no es mina en los siguientes bloques, a los pies, ojos o encima. */
    private boolean hayPared(Minecraft mc, LocalPlayer p, float haciaYaw) {
        Vec3 dir = direccion(haciaYaw);
        BlockPos yo = new BlockPos(p.blockPosition().getX(), capaY, p.blockPosition().getZ());
        int dx = (int) Math.round(dir.x);
        int dz = (int) Math.round(dir.z);
        for (int i = 1; i <= ANTES; i++) {
            for (int dy = 0; dy <= 2; dy++) {
                BlockPos pos = yo.offset(dx * i, dy, dz * i);
                BlockState s = mc.level.getBlockState(pos);
                if (!esMina(s) && !s.getCollisionShape(mc.level, pos).isEmpty()) return true;
            }
            if (mc.level.getBlockState(yo.offset(dx * i, -1, dz * i)).isAir()) return true;
        }
        return false;
    }

    /** Parado ante una pared: girar hacia el mineral mas cercano. */
    private void elegirRumbo(Minecraft mc, LocalPlayer p) {
        BlockPos objetivo = masCercano(mc, p);
        if (objetivo == null) {
            modo = Modo.BAJAR;
            return;
        }
        double dx = objetivo.getX() + 0.5 - p.getX();
        double dz = objetivo.getZ() + 0.5 - p.getZ();
        float enX = dx > 0 ? -90 : 90;
        float enZ = dz > 0 ? 0 : 180;
        boolean primeroX = Math.abs(dx) > Math.abs(dz);
        // Los dos ejes que acercan y, si ambos tienen pared, los contrarios
        float[] opciones = {
                primeroX ? enX : enZ, primeroX ? enZ : enX,
                (primeroX ? enZ : enX) + 180, (primeroX ? enX : enZ) + 180 };
        for (float opcion : opciones) {
            if (!hayPared(mc, p, opcion)) {
                rumbo = opcion;
                modo = Modo.LINEA;
                return;
            }
        }
        estado(p, "rodeado, muevete un poco");
    }

    private BlockPos masCercano(Minecraft mc, LocalPlayer p) {
        BlockPos centro = new BlockPos(p.blockPosition().getX(), capaY + 1, p.blockPosition().getZ());
        BlockPos mejor = null;
        double mejorCoste = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(
                centro.offset(-RADIO, 0, -RADIO), centro.offset(RADIO, 0, RADIO))) {
            double dist = Math.sqrt(pos.distSqr(centro));
            if (dist >= mejorCoste) continue;
            if (esMineral(mc.level.getBlockState(pos))) {
                // A igual distancia gana el que pide girar menos
                float giro = Math.abs(Mth.wrapDegrees(
                        yawHacia(p, pos.getX() + 0.5, pos.getZ() + 0.5) - p.getYRot()));
                // Se prefieren los que estan en linea recta
                boolean enLinea = pos.getX() == centro.getX() || pos.getZ() == centro.getZ();
                double coste = (enLinea ? dist : dist * 1.5) + giro / 180.0;
                if (coste < mejorCoste) {
                    mejorCoste = coste;
                    mejor = pos.immutable();
                }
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
            modo = Modo.LINEA;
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

    /** Lo que se puede atravesar picando. */
    private static boolean esMina(BlockState s) {
        return esMineral(s) || s.is(Blocks.STONE) || s.is(Blocks.COBBLESTONE)
                || s.is(Blocks.DEEPSLATE) || s.is(Blocks.COBBLED_DEEPSLATE);
    }

    /** Minerales y bloques de mineral. */
    private static boolean esMineral(BlockState s) {
        return s.is(BlockTags.COAL_ORES) || s.is(BlockTags.IRON_ORES) || s.is(BlockTags.COPPER_ORES)
                || s.is(BlockTags.GOLD_ORES) || s.is(BlockTags.REDSTONE_ORES) || s.is(BlockTags.LAPIS_ORES)
                || s.is(BlockTags.DIAMOND_ORES) || s.is(BlockTags.EMERALD_ORES)
                || s.is(Blocks.NETHER_QUARTZ_ORE) || s.is(Blocks.ANCIENT_DEBRIS)
                || s.is(Blocks.COAL_BLOCK) || s.is(Blocks.IRON_BLOCK) || s.is(Blocks.GOLD_BLOCK)
                || s.is(Blocks.REDSTONE_BLOCK) || s.is(Blocks.LAPIS_BLOCK) || s.is(Blocks.DIAMOND_BLOCK)
                || s.is(Blocks.EMERALD_BLOCK) || s.is(Blocks.NETHERITE_BLOCK)
                || s.is(Blocks.COPPER_BLOCK);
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

    private void correr(Minecraft mc, boolean si) {
        mc.options.keyUp.setDown(si);
        mc.options.keySprint.setDown(si);
        // Si choca con un bloque de abajo, lo salta
        LocalPlayer p = mc.player;
        chocando = si && p != null && p.horizontalCollision ? chocando + 1 : 0;
        boolean saltar = chocando > 40 && p.onGround(); // 40 ticks = 2 segundos
        mc.options.keyJump.setDown(saltar);
        if (saltar) chocando = 0;
    }

    private void soltar(Minecraft mc) {
        correr(mc, false);
    }

    private static void estado(LocalPlayer p, String texto) {
        p.displayClientMessage(Component.literal("AutoMine: " + texto), true);
    }
}
