package com.tellomodern.controller.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.tabs.TabLayout
import com.tellomodern.controller.R
import com.tellomodern.controller.controller.GameSirBleManager
import com.tellomodern.controller.controller.HidGamepadHandler
import com.tellomodern.controller.controller.T1dParsedState
import com.tellomodern.controller.databinding.DialogTutorialBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class TutorialDialog(
    context: Context,
    private val bleManager: GameSirBleManager,
    private val hidHandler: HidGamepadHandler
) : Dialog(context) {

    private lateinit var binding: DialogTutorialBinding
    private var uiScope: CoroutineScope? = null

    private val buttonDocs = mapOf(
        "R2" to Triple("Gatilho Direito (R2 / RT)", "Modificador de segurança", "Segure + Y para Decolar/Pousar\nSegure + B para Cancelar Pouso"),
        "L2" to Triple("Gatilho Esquerdo (L2 / LT)", "Modificador Sport & Flips", "Segurar sozinho: Modo FAST (Sport)\nSegure + D-Pad ↑/↓/←/→: Flip 360°"),
        "R1" to Triple("Ombro Direito (R1 / RB)", "Câmera — Foto Instantânea", "Toque: Tirar Foto (JPG)\nCombo R1+L1+C1+C2: Emergência"),
        "L1" to Triple("Ombro Esquerdo (L1 / LB)", "Câmera — Gravação de Vídeo", "Toque: Iniciar / Parar Gravação MP4\nCombo R1+L1+C1+C2: Emergência"),
        "Y" to Triple("Botão Y / △", "Topo do bloco direito", "Com R2 segurado: Decolar ou Pousar\nSozinho: Solicitar I-Frame H.264"),
        "B" to Triple("Botão B / ○", "Direita do bloco direito", "Com R2 segurado: Cancelar Pouso / Freio"),
        "A" to Triple("Botão A / ✕", "Inferior do bloco direito", "Toque: Alternar Modo Bounce (0,5m–1,2m)"),
        "X" to Triple("Botão X / □", "Esquerda do bloco direito", "Toque: Alternar Câmera 4:3 Wide ↔ 16:9 Zoom"),
        "C1" to Triple("Botão C1 / Select", "Central esquerdo", "Toque (no chão): Throw & Go\nCombo C1+C2+L1+R1: Parada de Emergência"),
        "C2" to Triple("Botão C2 / Start", "Central direito", "Toque (voando): Palm Land (pouso na mão)\nCombo C1+C2+L1+R1: Parada de Emergência"),
        "Menu" to Triple("Botão Power Central", "Energia BLE", "Liga/desliga o GameSir T1d (não controla o voo)"),
        "up" to Triple("D-Pad Cima (↑)", "Direcional superior", "Sozinho: Aumentar Exposição EV (+)\nCom L2 segurado: Flip Frente"),
        "down" to Triple("D-Pad Baixo (↓)", "Direcional inferior", "Sozinho: Reduzir Exposição EV (-)\nCom L2 segurado: Flip Trás"),
        "left" to Triple("D-Pad Esquerda (←)", "Direcional esquerdo", "Com L2 segurado: Flip Esquerda"),
        "right" to Triple("D-Pad Direita (→)", "Direcional direito", "Com L2 segurado: Flip Direita")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogTutorialBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        binding.btnCloseTutorial.setOnClickListener { dismiss() }

        val tabs = listOf("Mapa Interativo de Botões", "Como Ligar & Conectar", "Como Pilotar & Modos")
        val panels = listOf(binding.panelTutButtons, binding.panelTutConnect, binding.panelTutSticks)
        tabs.forEach { t -> binding.tabLayoutTut.addTab(binding.tabLayoutTut.newTab().setText(t)) }
        binding.tabLayoutTut.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                panels.forEachIndexed { idx, v -> v.visibility = if (idx == tab.position) View.VISIBLE else View.GONE }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        binding.diagramTutInteractive.onButtonSelected = { key -> inspectButton(key) }
        binding.txtTutAllCombos.text = """
            • R2 + Y : Decolar / Pousar Automático (segurança)
            • R2 + B : Cancelar Pouso / Freio no Ar
            • L2 + D-Pad ↑/↓/←/→ : Flip 360° (bateria > 50%)
            • L2 (segurar) : Modo FAST (Sport) temporário
            • R1 : Tirar Foto (JPG)  |  L1 : Gravar / Parar MP4
            • A : Modo Bounce  |  X : Alternar 4:3 ↔ 16:9
            • D-Pad ↑/↓ : Exposição EV  |  Y : I-Frame H.264
            • C1 : Throw & Go  |  C2 : Palm Land
            • C1 + C2 + L1 + R1 : EMERGÊNCIA (corta motores!)
        """.trimIndent()

        populateSmartModes()

        uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob()).also { scope ->
            scope.launch {
                bleManager.state.collectLatest { st ->
                    if (st.connected) onControllerLiveState(st.raw)
                }
            }
            scope.launch {
                hidHandler.state.collectLatest { hid ->
                    if (hid.active && !bleManager.state.value.connected) onControllerLiveState(hid.raw)
                }
            }
        }
    }

    private fun onControllerLiveState(raw: T1dParsedState) {
        binding.diagramTutInteractive.updateLiveState(raw)
        val pressed = raw.buttons.entries.firstOrNull { it.value }?.key
        if (pressed != null) inspectButton(pressed)
    }

    private fun inspectButton(key: String) {
        val doc = buttonDocs[key] ?: Triple(key, "Botão do controle", "Sem função mapeada")
        binding.diagramTutInteractive.setSelectedButton(key)
        binding.txtTutBtnName.text = doc.first
        binding.txtTutBtnEquiv.text = doc.second
        binding.txtTutBtnActions.text = doc.third
    }

    private fun populateSmartModes() {
        val modes = listOf(
            Triple(R.drawable.pic_guide_mode_throw_go_s, "Throw & Go", "Motores giram devagar; lance o drone suavemente para cima em até 5s para pairar."),
            Triple(R.drawable.pic_guide_mode_bounce_s, "Modo Bounce", "Sobe e desce automaticamente entre 0,5 m e 1,2 m sobre superfície plana."),
            Triple(R.drawable.pic_guide_mode_roll_s, "8D Flips", "Cambalhotas 360° em várias direções (requer bateria > 50% e espaço livre)."),
            Triple(R.drawable.pic_guide_mode_360_s, "360° Vídeo", "Gira suavemente em torno de si enquanto grava vídeo."),
            Triple(R.drawable.pic_guide_mode_circle_s, "Círculo", "Orbite um ponto de interesse mantendo o enquadramento."),
            Triple(R.drawable.pic_guide_mode_up_out_s, "Up & Away", "Sobe e recua afastando a câmera em plano aberto.")
        )
        binding.containerSmartModes.removeAllViews()
        for ((resId, title, desc) in modes) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#0E1626"))
                setPadding(10, 8, 10, 8)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 6
                }
            }
            val img = ImageView(context).apply {
                setImageResource(resId)
                layoutParams = LinearLayout.LayoutParams(110, 74)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.parseColor("#090D16"))
            }
            val txt = TextView(context).apply {
                text = "$title\n$desc"
                setTextColor(Color.WHITE)
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 10 }
            }
            row.addView(img)
            row.addView(txt)
            binding.containerSmartModes.addView(row)
        }
    }

    override fun onStop() {
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }
}
