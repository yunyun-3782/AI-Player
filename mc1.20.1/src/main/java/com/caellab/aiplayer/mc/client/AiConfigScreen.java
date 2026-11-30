package com.caellab.aiplayer.mc.client;

import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.Provider;
import com.caellab.aiplayer.llm.Providers;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * 游戏内设置：按 K 打开。单机/局域网直接改同一份 config/aiplayer.json。
 */
public final class AiConfigScreen extends Screen {
    private final AiConfig config;
    private int providerIndex;
    private Button providerButton;
    private EditBox nameField;
    private EditBox baseUrlField;
    private EditBox modelField;
    private EditBox keyField;

    public AiConfigScreen() {
        super(Component.literal("AI Player 设置"));
        this.config = AiConfig.get();
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        providerIndex = Math.max(0, Providers.ALL.indexOf(Providers.find(config.provider)));

        providerButton = Button.builder(Component.literal(providerLabel()), button -> cycleProvider())
                .bounds(cx - 150, 36, 300, 20)
                .build();
        this.addRenderableWidget(providerButton);

        nameField = new EditBox(this.font, cx - 150, 70, 300, 20, Component.literal("AI 名字"));
        nameField.setMaxLength(16);
        nameField.setValue(config.botName == null ? "" : config.botName);
        this.addRenderableWidget(nameField);

        baseUrlField = new EditBox(this.font, cx - 150, 104, 300, 20, Component.literal("Base URL"));
        baseUrlField.setMaxLength(300);
        baseUrlField.setValue(config.baseUrl == null ? "" : config.baseUrl);
        this.addRenderableWidget(baseUrlField);

        modelField = new EditBox(this.font, cx - 150, 138, 220, 20, Component.literal("模型"));
        modelField.setMaxLength(200);
        modelField.setValue(config.model == null ? "" : config.model);
        this.addRenderableWidget(modelField);

        this.addRenderableWidget(Button.builder(Component.literal("下个模型"), button -> cycleModel())
                .bounds(cx + 75, 138, 75, 20)
                .build());

        keyField = new EditBox(this.font, cx - 150, 172, 300, 20, Component.literal("API Key"));
        keyField.setMaxLength(500);
        keyField.setValue(config.effectiveApiKey());
        this.addRenderableWidget(keyField);

        this.addRenderableWidget(Button.builder(Component.literal("保存"), button -> save())
                .bounds(cx - 150, 198, 145, 20)
                .build());
        this.addRenderableWidget(Button.builder(Component.literal("取消"), button -> this.onClose())
                .bounds(cx + 5, 198, 145, 20)
                .build());
    }

    private String providerLabel() {
        Provider provider = Providers.ALL.get(providerIndex);
        return "供应商：" + provider.name() + (provider.wire().equals("anthropic") ? "（Anthropic 协议）" : "");
    }

    private void cycleProvider() {
        providerIndex = (providerIndex + 1) % Providers.ALL.size();
        Provider provider = Providers.ALL.get(providerIndex);
        config.provider = provider.id();
        config.wire = provider.wire();
        config.baseUrl = provider.baseUrl();
        if (!provider.models().isEmpty()) {
            Provider.ModelInfo first = provider.models().get(0);
            config.model = first.id();
            config.vision = first.vision();
        }
        baseUrlField.setValue(config.baseUrl == null ? "" : config.baseUrl);
        modelField.setValue(config.model == null ? "" : config.model);
        keyField.setValue(config.effectiveApiKey());
        providerButton.setMessage(Component.literal(providerLabel()));
    }

    private void cycleModel() {
        List<Provider.ModelInfo> models = Providers.ALL.get(providerIndex).models();
        if (models.isEmpty()) {
            return;
        }
        String current = modelField.getValue().trim();
        int index = -1;
        for (int i = 0; i < models.size(); i++) {
            if (models.get(i).id().equals(current)) {
                index = i;
                break;
            }
        }
        Provider.ModelInfo next = models.get((index + 1) % models.size());
        modelField.setValue(next.id());
        config.vision = next.vision();
    }

    private void save() {
        String name = nameField.getValue().trim();
        config.botName = name.isEmpty() ? "AI" : name;
        config.baseUrl = baseUrlField.getValue().trim();
        config.model = modelField.getValue().trim();
        Provider.ModelInfo info = Providers.findModel(config.provider, config.model);
        if (info != null) {
            config.vision = info.vision();
        }
        config.setApiKey(keyField.getValue());
        config.save();
        this.onClose();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics);
        int cx = this.width / 2;
        graphics.drawCenteredString(this.font, this.title, cx, 15, 0xFFFFFF);
        graphics.drawString(this.font, "AI 名字", cx - 150, 58, 0xA0A0A0, false);
        graphics.drawString(this.font, "Base URL", cx - 150, 92, 0xA0A0A0, false);
        graphics.drawString(this.font, "模型", cx - 150, 126, 0xA0A0A0, false);
        graphics.drawString(this.font, "API Key", cx - 150, 160, 0xA0A0A0, false);
        graphics.drawString(this.font, "图片输入：" + (config.vision ? "开" : "关") + "（随预设模型自动同步）", cx - 150, 226, 0x808080, false);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
