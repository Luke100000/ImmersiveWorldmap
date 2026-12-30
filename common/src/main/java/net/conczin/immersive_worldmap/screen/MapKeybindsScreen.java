package net.conczin.immersive_worldmap.screen;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.Arrays;
import java.util.List;

public class MapKeybindsScreen extends Screen {
    private final Screen parent;
    private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
    private KeybindList list;
    private Button resetAllButton;
    private MapKeybind selected;

    public MapKeybindsScreen(Screen parent) {
        super(Component.translatable("screen.immersive_worldmap.keybinds.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        layout.addTitleHeader(title, font);
        list = layout.addToContents(new KeybindList(minecraft));

        resetAllButton = Button.builder(Component.translatable("controls.resetAll"), button -> {
            MapKeybind.resetAll();
            selected = null;
            refresh();
        }).build();
        LinearLayout footer = layout.addToFooter(LinearLayout.horizontal().spacing(8));
        footer.addChild(resetAllButton);
        footer.addChild(Button.builder(CommonComponents.GUI_DONE, button -> onClose()).build());

        layout.visitWidgets(this::addRenderableWidget);
        repositionElements();
        refresh();
    }

    @Override
    protected void repositionElements() {
        layout.arrangeElements();
        list.updateSize(width, layout);
    }

    private void refresh() {
        list.children().forEach(KeybindList.KeyEntry::refresh);
        resetAllButton.active = Arrays.stream(MapKeybind.values()).anyMatch(bind -> !bind.isDefault());
    }

    private void bind(InputConstants.Key key) {
        selected.setKey(key);
        selected = null;
        refresh();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (selected == null) {
            return super.mouseClicked(event, doubleClick);
        }
        if (selected.isDrag()) {
            bind(InputConstants.Type.MOUSE.getOrCreate(event.button()));
        } else {
            selected = null;
            refresh();
        }
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (selected == null) {
            return super.keyPressed(event);
        }
        if (event.isEscape()) {
            bind(InputConstants.UNKNOWN);
        } else if (!selected.isDrag()) {
            bind(InputConstants.getKey(event));
        }
        return true;
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private class KeybindList extends ContainerObjectSelectionList<KeybindList.KeyEntry> {
        private KeybindList(Minecraft minecraft) {
            super(minecraft, MapKeybindsScreen.this.width, layout.getContentHeight(), layout.getHeaderHeight(), 20);
            Arrays.stream(MapKeybind.values()).filter(MapKeybind::isEnabled).forEach(bind -> addEntry(new KeyEntry(bind)));
        }

        @Override
        public int getRowWidth() {
            return 340;
        }

        private class KeyEntry extends ContainerObjectSelectionList.Entry<KeyEntry> {
            private final MapKeybind bind;
            private final Component name;
            private final Button changeButton;
            private final Button resetButton;

            private KeyEntry(MapKeybind bind) {
                this.bind = bind;
                this.name = Component.translatable(bind.translationKey());
                this.changeButton = Button.builder(name, button -> {
                    selected = bind;
                    MapKeybindsScreen.this.refresh();
                }).bounds(0, 0, 95, 20).build();
                this.resetButton = Button.builder(Component.translatable("controls.reset"), button -> {
                    bind.reset();
                    selected = null;
                    MapKeybindsScreen.this.refresh();
                }).bounds(0, 0, 50, 20).build();
            }

            private void refresh() {
                resetButton.active = !bind.isDefault();
                if (selected == bind) {
                    Component key = bind.isDrag() ? Component.translatable("screen.immersive_worldmap.keybinds.waiting_mouse")
                            : bind.getDisplayName();
                    changeButton.setMessage(Component.literal("> ").append(key.copy().withStyle(ChatFormatting.WHITE))
                            .append(" <").withStyle(ChatFormatting.YELLOW));
                } else {
                    changeButton.setMessage(bind.getDisplayName().copy()
                            .withStyle(bind.hasConflict() ? ChatFormatting.RED : ChatFormatting.WHITE));
                }
            }

            @Override
            public void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
                int resetX = KeybindList.this.scrollBarX() - resetButton.getWidth() - 10;
                int buttonY = getContentY() - 2;
                resetButton.setPosition(resetX, buttonY);
                resetButton.extractRenderState(graphics, mouseX, mouseY, partialTick);
                changeButton.setPosition(resetX - 5 - changeButton.getWidth(), buttonY);
                changeButton.extractRenderState(graphics, mouseX, mouseY, partialTick);
                graphics.text(font, name, getContentX(), getContentYMiddle() - font.lineHeight / 2, 0xFFFFFFFF);
            }

            @Override
            public List<? extends GuiEventListener> children() {
                return List.of(changeButton, resetButton);
            }

            @Override
            public List<? extends NarratableEntry> narratables() {
                return List.of(changeButton, resetButton);
            }
        }
    }
}
