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
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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

        // Clic siempre pulsado, menos justo antes de saltar y durante el salto
        boolean saltando = modo == Modo.LINEA
                && (chocando > 35 || mc.options.keyJump.isDown() || !p.onGround());
        mc.options.keyAttack.setDown(activo && !saltando);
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
        if (hayPared(mc, p, rumbo) || !quedaEnLinea(mc, p, rumbo)) {
            soltar(mc); // para en el mismo tick
            modo = Modo.GIRO;
            return;
        }
        girar(p, rumbo, alturaBase);
        correr(mc, mirandoHacia(p, rumbo));
        estado(p, "en linea, picando");
    }

    /** Hay algo que no es mina delante, en cualquier angulo, a los pies, ojos o encima. */
    private boolean hayPared(Minecraft mc, LocalPlayer p, float haciaYaw) {
        Vec3 dir = direccion(haciaYaw);
        for (double d = 0.5; d <= ANTES; d += 0.5) {
            for (double ancho = -0.3; ancho <= 0.3; ancho += 0.3) {
                double x = p.getX() + dir.x * d - dir.z * ancho;
                double z = p.getZ() + dir.z * d + dir.x * ancho;
                BlockPos base = BlockPos.containing(x, capaY, z);
                for (int dy = 0; dy <= 2; dy++) {
                    BlockPos pos = base.above(dy);
                    BlockState s = mc.level.getBlockState(pos);
                    if (!esMina(s) && !s.getCollisionShape(mc.level, pos).isEmpty()) return true;
                }
                if (mc.level.getBlockState(base.below()).isAir()) return true;
            }
        }
        return false;
    }

    /** Queda algun mineral delante (3 de ancho y 3 de alto) antes de la pared. */
    private boolean quedaEnLinea(Minecraft mc, LocalPlayer p, float haciaYaw) {
        Vec3 dir = direccion(haciaYaw);
        for (double d = 0.5; d <= RADIO; d += 0.5) {
            for (int ancho = -1; ancho <= 1; ancho++) {
                double x = p.getX() + dir.x * d - dir.z * ancho;
                double z = p.getZ() + dir.z * d + dir.x * ancho;
                BlockPos base = BlockPos.containing(x, capaY, z);
                for (int dy = 0; dy <= 2; dy++) {
                    BlockState s = mc.level.getBlockState(base.above(dy));
                    if (esMineral(s)) return true;
                    // Pared en el centro: ahi acaba la linea
                    if (ancho == 0 && !s.isAir() && !esMina(s)) return false;
                }
            }
        }
        return false;
    }

    /** Girar hasta el mineral mas cercano que se vea. */
    private void elegirRumbo(Minecraft mc, LocalPlayer p) {
        BlockPos centro = new BlockPos(p.blockPosition().getX(), capaY + 1, p.blockPosition().getZ());
        List<BlockPos> minerales = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(
                centro.offset(-RADIO, 0, -RADIO), centro.offset(RADIO, 0, RADIO))) {
            if (esMineral(mc.level.getBlockState(pos))) minerales.add(pos.immutable());
        }
        if (minerales.isEmpty()) {
            modo = Modo.BAJAR;
            return;
        }
        minerales.sort(Comparator.comparingDouble(pos -> pos.distSqr(centro)));

        Float tapado = null; // por si no se ve ninguno
        int probados = 0;
        for (BlockPos pos : minerales) {
            float yaw = yawHacia(p, pos.getX() + 0.5, pos.getZ() + 0.5);
            if (hayPared(mc, p, yaw) || !quedaEnLinea(mc, p, yaw)) continue;
            if (seVe(mc, p, pos)) {
                rumbo = yaw;
                modo = Modo.LINEA;
                return;
            }
            if (tapado == null) tapado = yaw;
            if (++probados >= 300) break; // limite para que no de tirones
        }
        if (tapado != null) {
            rumbo = tapado;
            modo = Modo.LINEA;
        } else {
            estado(p, "rodeado, muevete un poco");
        }
    }

    private static boolean seVe(Minecraft mc, LocalPlayer p, BlockPos pos) {
        BlockHitResult hit = mc.level.clip(new ClipContext(p.getEyePosition(), Vec3.atCenterOf(pos),
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(pos);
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
        estado(p, "bajando, picando");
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
        return Math.abs(Mth.wrapDegrees(yaw - p.getYRot())) < 5f;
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
        mc.options.keyAttack.setDown(false);
    }

    private static void estado(LocalPlayer p, String texto) {
        p.displayClientMessage(Component.literal("AutoMine: " + texto), true);
    }
}
