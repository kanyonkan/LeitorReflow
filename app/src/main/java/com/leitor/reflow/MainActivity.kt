package com.leitor.reflow

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.Paint
import android.graphics.RectF
import android.util.LruCache
import android.view.HapticFeedbackConstants
import java.io.File
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import androidx.appcompat.widget.SwitchCompat
import android.widget.EditText
import com.tom_roush.pdfbox.text.PDFTextStripper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import android.os.Environment
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * HorizontalScrollView mede o filho sem limite de largura e ignora o width dele.
 * Aqui o filho é medido exatamente com a largura definida (tela x zoom), então o
 * texto do refluxo quebra na largura da tela.
 */
/**
 * Página do formato horizontal. No deslize vertical com inércia, [flingPlan] decide até onde a
 * página corre sozinha (um pouco, uma tela ou até o limite).
 */
open class PageScrollView(context: Context) : ScrollView(context) {
    /** (velocidade, posição atual, posição ao encostar, máximo) → (destino, duração); null = inércia normal. */
    var flingPlan: ((Int, Int, Int, Int) -> Pair<Int, Long>?)? = null
    private var startY = 0
    private var glide: android.animation.ObjectAnimator? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            glide?.cancel() // tocar na tela interrompe o movimento
            startY = scrollY
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun fling(velocityY: Int) {
        val max = ((getChildAt(0)?.height ?: 0) - (height - paddingTop - paddingBottom)).coerceAtLeast(0)
        val plan = if (velocityY == 0) null else flingPlan?.invoke(velocityY, scrollY, startY, max)
        if (plan == null) {
            super.fling(velocityY)
            return
        }
        glide?.cancel()
        glide = android.animation.ObjectAnimator.ofInt(this, "scrollY", scrollY, plan.first).apply {
            duration = plan.second
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            start()
        }
    }
}

/**
 * Página do Refluxo (formato horizontal): o texto selecionável pede foco ao receber o conteúdo e o
 * ScrollView rolava sozinho até ele, deixando a página na primeira entrada sem as linhas do topo.
 * Aqui a rolagem só acontece pelo dedo.
 */
class NoAutoScrollView(context: Context) : PageScrollView(context) {
    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int = 0
}

class FixedWidthScroll(context: Context) : HorizontalScrollView(context) {

    /**
     * Sem zoom lateral não há o que rolar aqui: deixa o arrasto para os lados com a lista
     * (troca de página no formato horizontal). O HorizontalScrollView puro interceptaria o gesto.
     */
    /** O movimento só vira rolagem lateral se for claramente horizontal. */
    var verticalBias = false

    /** (velocidade, posição atual, posição ao encostar, máximo) → (destino, duração); null = inércia normal. */
    var flingPlan: ((Int, Int, Int, Int) -> Pair<Int, Long>?)? = null
    private var startX = 0
    private var glide: android.animation.ObjectAnimator? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            glide?.cancel()
            startX = scrollX
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun fling(velocityX: Int) {
        glide?.cancel()
        val max = ((getChildAt(0)?.width ?: 0) - (width - paddingLeft - paddingRight)).coerceAtLeast(0)
        val plan = if (velocityX == 0) null else flingPlan?.invoke(velocityX, scrollX, startX, max)
        if (plan == null) {
            super.fling(velocityX)
            return
        }
        glide = android.animation.ObjectAnimator.ofInt(this, "scrollX", scrollX, plan.first).apply {
            duration = plan.second
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            start()
        }
    }
    private var downX = 0f
    private var downY = 0f

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!canScrollHorizontally(1) && !canScrollHorizontally(-1)) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
            }
            MotionEvent.ACTION_MOVE -> if (verticalBias) {
                // um pequeno desvio para o lado não rouba o gesto de deslizar para cima/baixo
                val dx = kotlin.math.abs(ev.x - downX)
                val dy = kotlin.math.abs(ev.y - downY)
                if (dx < 2f * dy) return false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun measureChildWithMargins(
        child: View,
        parentWidthMeasureSpec: Int,
        widthUsed: Int,
        parentHeightMeasureSpec: Int,
        heightUsed: Int
    ) {
        val lp = child.layoutParams as ViewGroup.MarginLayoutParams
        if (lp.width <= 0) {
            super.measureChildWithMargins(
                child, parentWidthMeasureSpec, widthUsed, parentHeightMeasureSpec, heightUsed
            )
            return
        }
        val w = MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY)
        val h = getChildMeasureSpec(
            parentHeightMeasureSpec,
            paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin + heightUsed,
            lp.height
        )
        child.measure(w, h)
    }
}

/** LinearLayoutManager que permite travar a rolagem lateral feita com o dedo. */
class PagerLayoutManager(context: Context, orientation: Int) :
    LinearLayoutManager(context, orientation, false) {
    var userScrollEnabled = true

    /** Trava de troca por deslizamento (quadrinhos): o arrasto do dedo não sai da página atual. */
    var swipeLock = false
    private var dragging = false
    private var anchor = -1

    override fun onScrollStateChanged(state: Int) {
        super.onScrollStateChanged(state)
        dragging = state == RecyclerView.SCROLL_STATE_DRAGGING
        if (dragging) {
            val vert = orientation == VERTICAL
            val lo = if (vert) paddingTop else paddingLeft
            val hi = if (vert) height - paddingBottom else width - paddingRight
            var best = -1
            var bestO = Int.MIN_VALUE
            for (i in 0 until childCount) {
                val v = getChildAt(i) ?: continue
                val a = if (vert) getDecoratedTop(v) else getDecoratedLeft(v)
                val b = if (vert) getDecoratedBottom(v) else getDecoratedRight(v)
                val o = minOf(b, hi) - maxOf(a, lo)
                if (o > bestO) { bestO = o; best = getPosition(v) }
            }
            anchor = best
        }
    }

    /** Quanto falta para a borda da página âncora no sentido do deslize (positivo = para baixo). */
    fun edgeDelta(fingerUp: Boolean): Int {
        val v = findViewByPosition(anchor) ?: return 0
        val lo = paddingTop
        val hi = height - paddingBottom
        return if (fingerUp) maxOf(0, getDecoratedBottom(v) - hi) else -maxOf(0, lo - getDecoratedTop(v))
    }

    /** Limita o arrasto do dedo ao que ainda cabe dentro da página âncora. */
    private fun clampDrag(d: Int, vert: Boolean): Int {
        val v = findViewByPosition(anchor) ?: return 0
        val lo = if (vert) paddingTop else paddingLeft
        val hi = if (vert) height - paddingBottom else width - paddingRight
        val start = if (vert) getDecoratedTop(v) else getDecoratedLeft(v)
        val end = if (vert) getDecoratedBottom(v) else getDecoratedRight(v)
        return if (d > 0) minOf(d, maxOf(0, end - hi)) else maxOf(d, -maxOf(0, lo - start))
    }

    /**
     * Posição do último salto direto. Durante o processamento do Refluxo cada atualização de página
     * fazia a lista se re-ancorar sozinha numa página antiga (a lista voltava a
     * ela sem nenhuma rolagem). Enquanto o usuário (ou uma rolagem animada) não mexer na lista,
     * cada novo layout reafirma o destino do salto.
     */
    private var stickPos = -1
    private var stickOff = 0

    override fun scrollToPositionWithOffset(position: Int, offset: Int) {
        stickPos = position
        stickOff = offset
        super.scrollToPositionWithOffset(position, offset)
    }

    override fun scrollToPosition(position: Int) {
        stickPos = position
        stickOff = 0
        super.scrollToPosition(position)
    }

    override fun startSmoothScroll(smoothScroller: RecyclerView.SmoothScroller) {
        stickPos = -1
        super.startSmoothScroll(smoothScroller)
    }

    override fun onAdapterChanged(oldAdapter: RecyclerView.Adapter<*>?, newAdapter: RecyclerView.Adapter<*>?) {
        stickPos = -1
        super.onAdapterChanged(oldAdapter, newAdapter)
    }

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        if (stickPos >= 0 && !state.isPreLayout && state.itemCount > stickPos) {
            // sempre reafirma: o registro mostrou layouts que, mesmo com a lista no destino,
            // se ancoravam na página antiga (a lista alternava entre o destino e a página antiga)
            super.scrollToPositionWithOffset(stickPos, stickOff)
        } else if (state.itemCount <= stickPos) {
            stickPos = -1
        }
        super.onLayoutChildren(recycler, state)
    }

    override fun scrollVerticallyBy(dy: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        var d = dy
        if (swipeLock && dragging && d != 0) d = clampDrag(d, true)
        if (d != 0) stickPos = -1
        if (d == 0) return 0
        val r = super.scrollVerticallyBy(d, recycler, state)
        return r
    }

    override fun scrollHorizontallyBy(dx: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        var d = dx
        if (swipeLock && dragging && d != 0) d = clampDrag(d, false)
        if (d != 0) stickPos = -1
        if (d == 0) return 0
        val r = super.scrollHorizontallyBy(d, recycler, state)
        return r
    }

    override fun canScrollHorizontally(): Boolean = userScrollEnabled && super.canScrollHorizontally()

    // o texto selecionável do Refluxo pede foco a cada atualização da página; com isso a lista
    // rolava de volta para a página que estava em foco e desfazia a troca de página pelo toque
    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: android.graphics.Rect,
        immediate: Boolean, focusedChildVisible: Boolean
    ): Boolean = false
}

/**
 * Texto selecionável (pressionar e arrastar para marcar e copiar) que também
 * reage ao toque simples sobre links (ClickableSpan).
 *
 * Se, depois de um toque longo, o Android não iniciar a seleção, chama
 * [onLongPressNoSelection] (usado para abrir a janela de texto da página).
 */
class LinkTextView(context: Context) : TextView(context) {

    var onLongPressNoSelection: (() -> Unit)? = null

    /** Tira a marcação do texto (e a barra de copiar). */
    fun clearMarking() {
        val t = text
        if (t is android.text.Spannable) android.text.Selection.removeSelection(t)
        clearFocus()
        setTextIsSelectable(false)
        setTextIsSelectable(true)
    }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val l = layout ?: return false
            val sp = text as? Spanned ?: return false
            val x = e.x - totalPaddingLeft + scrollX
            val y = e.y - totalPaddingTop + scrollY
            if (y < 0 || y > l.height) return false
            val line = l.getLineForVertical(y.toInt())
            if (x < l.getLineLeft(line) || x > l.getLineRight(line)) return false
            val off = l.getOffsetForHorizontal(line, x)
            val spans = sp.getSpans(off, off, ClickableSpan::class.java)
            if (spans.isNotEmpty()) {
                spans[0].onClick(this@LinkTextView)
                return true
            }
            return false
        }

        override fun onLongPress(e: MotionEvent) {
            val cb = onLongPressNoSelection ?: return
            postDelayed({
                if (isAttachedToWindow && !hasSelection()) cb()
            }, 450)
        }
    })

    // O Android marca a palavra com dois toques rápidos. Aqui o segundo toque de um duplo toque
    // é engolido: a palavra só é marcada ao tocar e segurar. (O duplo toque continua chegando
    // à Activity, que usa o gesto para alternar entre Original e Refluxo.)
    private var lastTapUp = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var swallow = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dt = event.eventTime - lastTapUp
                swallow = dt in 1..android.view.ViewConfiguration.getDoubleTapTimeout().toLong() &&
                    abs(event.x - lastTapX) < 120f && abs(event.y - lastTapY) < 120f
            }
            MotionEvent.ACTION_UP -> {
                if (!swallow && event.eventTime - event.downTime < 400) {
                    lastTapUp = event.eventTime
                    lastTapX = event.x
                    lastTapY = event.y
                } else {
                    lastTapUp = 0L
                }
            }
        }
        if (swallow) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) swallow = false
            return true
        }
        detector.onTouchEvent(event)
        return super.onTouchEvent(event)
    }
}

/** Imagem da página que também desenha a marcação do texto selecionado (modo Original). */
class PageImageView(context: Context) : ImageView(context) {
    /** Retângulos marcados, em pontos da página (origem no canto superior esquerdo). */
    var selRects: List<RectF> = emptyList()
    var pageW = 0f
    var pageH = 0f
    private val paint = Paint().apply {
        color = Color.argb(90, 50, 120, 255)
        style = Paint.Style.FILL
    }

    // pedaço da página redesenhado em resolução total (só a parte visível, com zoom alto)
    private var tile: Bitmap? = null
    private val tileSrc = Rect()
    private val tileDst = Rect()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    var tileKey = ""

    fun setTile(b: Bitmap?, srcW: Int, srcH: Int, dst: Rect?, key: String) {
        tile = b
        tileKey = key
        if (b != null && dst != null) {
            tileSrc.set(0, 0, srcW, srcH)
            tileDst.set(dst)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val t = tile
        if (t != null) {
            tilePaint.colorFilter = colorFilter // mesmo filtro do modo noturno da página
            canvas.drawBitmap(t, tileSrc, tileDst, tilePaint)
        }
        if (selRects.isEmpty() || pageW <= 0f || pageH <= 0f) return
        val sx = width / pageW
        val sy = height / pageH
        for (r in selRects) {
            canvas.drawRect(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy, paint)
        }
    }
}

class MainActivity : AppCompatActivity() {

    private companion object {
        const val MAX_WINDOWS = 3 // PDFs abertos ao mesmo tempo (uma janela do Android para cada)
        @Volatile var liveWindows = 0 // janelas do app vivas neste processo
        @Volatile var lastResumed: java.lang.ref.WeakReference<MainActivity>? = null // janela usada por último
        @Volatile var windowsWithPdf = 0 // dessas, as que já têm um PDF aberto
        const val EXTRA_NEW_WINDOW = "novaJanela" // aberta por este app: não pergunta de novo
        const val ZOOM_MAX = 10f // zoom máximo do modo Original (era 3,75)
        const val ZOOM_STEP = 0.25f
        const val ZOOM_MIN = 0.75f // mesma escala do Refluxo: níveis de 1/16 (1 sp), de x0,75 até ZOOM_MAX
        const val ZOOM_UNIT = 1f / 16f
        const val TOP_BTN_DOC = "1 toque = Ocultar painel / 2 toques = Tela inicial do aplicativo"
        const val HOLD_FACTOR = 1.04f // A− / A+ segurados: cada passo do zoom automático
        // velocidade mínima (px/s) para o deslize virar a página; abaixo disso só move a página
        const val FAST_SWIPE = 1200f
        // distância da inércia do deslize = velocidade (px/s) x este tempo, limitada à página
        const val FLING_SECONDS = 0.3f
        // vertical: o deslize corre (velocidade em px/s x este tempo) px e desacelera; maior = corre mais longe
        const val VERTICAL_FLING_SECONDS = 0.8f
        const val SWIPE_FAST_DP = 900f // velocidade a partir da qual o deslize é "rápido"
        const val SWIPE_LONG_FRACTION = 0.25f // fração da tela a partir da qual o deslize é "longo"
        // região vertical onde o toque vale (fração da altura da tela): antes 0.25–0.75
        val INSTRUCTIONS = """Para abrir arquivos e fechar esta janela: toque no botão grande acima duas vezes.

Arquivos suportados: PDF, EPUB, DOCX, DOC, ODT, MOBI, TXT, RTF, AZW, PPT, PPTX, ODP, CBZ, CBR, CB7, JPG, JPEG, PNG, GIF, WEBP, AVIF, SVG, HEIC, HEIF, HIF, ICO

Este programa também cria e edita arquivos TXT.
Pode fazê-lo diretamente tocando no botão pequeno "TXT" acima (dentro do botão grande), ou pelos botões da interface de arquivos TXT (quando abre um arquivo TXT).

Painel de botões do Menu superior (ao abrir um arquivo):
Os botões mudam conforme o tipo de arquivo e modalidade de leitura.
O botão "Abrir" responde a três comandos distintos:
- Toque simples: abre a opção do Gerenciador de Arquivos.
- Toque duplo: abre esta janela de instruções.
- Toque triplo: abre a janela que lista os últimos arquivos abertos.

Toques no centro da tela:
1 toque: exibe/oculta o painel do menu superior e o Botão de página (embaixo).
2 toques: incrementa zoom um nível.
3 toques (PDF e ODT): troca o modo de exibição (PDF: Original/Refluxo); (ODT: Aproximado/Refluxo).

Botão de página (embaixo): permite pular para uma página desejada. O botão de retorno do Android leva de volta à página de partida.

Zoom:
Movimentos de pinça = zoom+ e zoom-.
Botões do Menu superior A+ e A- = zoom+ e zoom-.
2 toques = zoom+.

Toques nas laterais (somente toque simples) = Troca página (avança ou recua, conforme o lado).

Arrasto com o dedo:
Na maior parte da tela: troca uma página (avança ou recua conforme o sentido).
Na faixa inferior: avança ou recua várias páginas.
No modo vertical, a faixa da lateral direita também avança ou recua várias páginas.

Em arquivos de imagem (JPG, PNG, GIF...) o toque longo exibe as informações do arquivo e permite deletar.

Em figuras internas nos Documentos (PDF, EPUB, DOC, DOCX, e ODT):
Um toque na figura: abre a janela de ampliação (botões -, +, Ajustar e Fechar).
Toque longo na figura (na página ou na janela de ampliação): "Salvar imagem como", que abre o gerenciador de arquivos para escolher o nome e o local desejado.

Em PDF no modo Original não é possível salvar a imagem diretamente com o toque longo. Mude para Refluxo. Então use o toque longo. Caso deseje copiar a página inteira, toque no botão "Ver página" (que é exibido somente quando a opção "Detectar figuras de PDF escaneado no Refluxo" está ligada em "Configurar"). Então use o toque longo."""
        const val TAP_TOP = 0.08f
        const val TAP_BOTTOM = 1.01f // vai até a base da tela: a zona inferior também aceita os toques
        const val TEXT_DEFAULT = 16f // tamanho padrão do texto no Refluxo (antes 18f)
        const val TEXT_MIN = 12f
        const val TEXT_MAX = 40f
        const val RENDER_MAX_W = 2700 // largura máxima do desenho de base da página; acima disso o pedaço nítido completa
        const val RENDER_MAX_PIXELS = 12_000_000L // ~48 MB por página de base (o Android recusa bitmaps acima de ~100 MB)
        const val MAX_HITS = 300
        const val REFLOW_CACHE_VERSION = 2 // mude quando o método de extração mudar
    }

    private class PageText(
        val text: String, val spans: List<Reflow.Span>, val loaded: Boolean = true,
        val image: String? = null, // EPUB/DOCX: figura desta página (nome da parte dentro do zip)
        val fmts: List<EpubBook.Fmt> = emptyList() // DOCX: formatação do texto
    )
    private class ReflowData(val targets: List<LinkTarget>, val pages: List<PageText>)

    private val main = Handler(Looper.getMainLooper())

    // ---- modo refluxo (texto) ----
    private val pages = ArrayList<PageText>()
    private val reflowTargets = ArrayList<LinkTarget>()
    private var pagesUri: Uri? = null
    private var pagesComplete = false
    private var docKind = "" // formato convertido para EPUB ao abrir: MOBI, AZW ou RTF
    private var slideKind = "" // apresentação (PPT, PPTX, ODP): cada slide vira uma figura, no visualizador dos quadrinhos
    private var docIsMobi = false // MOBI: convertido para EPUB ao abrir (também marca docIsEpub)
    private var docIsEpub = false // arquivo aberto é EPUB (só Refluxo, sem modo Original)
    private var docIsDocx = false // arquivo aberto é DOCX (também vale para DOC: mesmo comportamento)
    private var docIsOdt = false // arquivo aberto é ODT (também conta como docIsDocx: mesmo comportamento)
    private var docIsDoc = false // arquivo aberto é DOC (o TXT também usa este caminho: só Refluxo)
    private var docIsTxt = false // arquivo aberto é TXT
    private var docIsComic = false // arquivo aberto é CBZ/CBR (quadrinhos: usa o visualizador do modo Original)
    private var docIsImage = false // foto solta (JPG, PNG, GIF, WebP, AVIF, SVG): também usa o visualizador de quadrinhos
    private var imgLastPage = -1 // foto em que a centralização automática já foi feita
    private var odtUri: Uri? = null // ODT aberto (o original, mesmo quando se vê o PDF aproximado)
    private var odtApprox = false // ODT: true = modo Aproximado (padrão), false = Refluxo
    private var pendingFrac = -1f // posição relativa (0..1) a restaurar ao trocar Aproximado/Refluxo
    private var askedStorage = false
    private var imgErrShown = false
    private var refUsedW = 1 // maior largura/altura de página usadas como referência no zoom < 1
    private var refUsedH = 1
    private fun zoomMax(): Float = if (docIsImage) 16f else ZOOM_MAX
    private var comicFiles = ArrayList<File>() // CBR/CB7 aberto aos poucos: uma imagem extraída por página
    private var comicNames: List<String> = emptyList() // imagem de cada página do CBZ/CBR
    private lateinit var searchBtnRef: Button
    private lateinit var swipeBtn: Button
    private lateinit var pageViewBtn: Button // Refluxo de PDF: ver e ampliar a página original
    private lateinit var rowTwo: LinearLayout
    private lateinit var rowOne: LinearLayout
    private lateinit var centerBtnRef: Button
    private lateinit var rotBtnRef: Button
    private val sizeBtns = ArrayList<Button>()
    private var openBtnMinH = 0
    private var swipeLock = false // quadrinhos e PDF Original: o deslizamento do dedo não troca de página
    private lateinit var pdfSwipeBtn: Button // o mesmo botão, na 2ª linha do menu do PDF (só modo Original)

    /** Trava de troca por deslizamento em vigor: quadrinhos, ou PDF no modo Original. */
    private fun lockOn(): Boolean = swipeLock && (docIsComic || (isPdfDoc() && !reflowMode))
    private val docxOriginal = true // DOCX: o texto sempre aparece com a formatação do documento
    private var epubFile: File? = null // cópia do EPUB aberto (acesso direto às figuras)
    @Volatile private var epubZip: java.util.zip.ZipFile? = null
    private val imgExec = Executors.newFixedThreadPool(2)
    private val epubBmp = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).toInt().coerceAtLeast(8 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // ---- modo original (imagem das páginas) ----
    private val sizes = ArrayList<IntArray>() // [largura, altura] de cada página
    private class PageInfo(val links: List<PageLink>, val targets: List<LinkTarget>)

    private val pageInfo = HashMap<Int, PageInfo>() // links de cada página, lidos sob demanda
    private val infoRequested = HashSet<Int>()
    private val wordCache = HashMap<Int, List<Word>>() // palavras para a seleção
    private val bmpCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6).toInt().coerceAtLeast(8 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val renderExec = Executors.newSingleThreadExecutor()
    private val rendererLock = Any()
    private var renderer: PdfRenderer? = null
    private var renderFd: ParcelFileDescriptor? = null

    // ---- documento PDFBox compartilhado (texto, links e seleção) ----
    private val textExec = Executors.newSingleThreadExecutor()
    private val docLock = Any()
    private var sharedDoc: PDDocument? = null
    private var sharedDocUri: Uri? = null
    private var docFile: File? = null // arquivo (ou caminho direto) de onde o documento compartilhado foi aberto
    private var docFis: java.io.FileInputStream? = null // canal de leitura direta (sem cópia) do PDF
    private var docChannel: java.nio.channels.FileChannel? = null
    private var docChLen = 0L
    private var docPfd: ParcelFileDescriptor? = null // mantém aberto o descritor quando o PDF é lido direto, sem cópia

    // ---- seleção de texto no modo original ----
    private var selPage = -1
    private var selWords: List<Word> = emptyList()
    private var selA = -1
    private var selB = -1
    private var selDragging = false
    private var selHolder: ImageAdapter.ImgVH? = null
    private var selX = 0f
    private var selY = 0f
    private lateinit var selBar: LinearLayout

    // ---- busca no documento ----
    private class SearchHit(val page: Int, val snippet: String)

    private val pageTexts = ArrayList<String>() // texto simples de cada página (espaços colapsados)
    private val pageFolded = ArrayList<String>() // o mesmo sem acentos e em minúsculas
    private var searchDocUri: Uri? = null
    private var searchToken = 0
    private var lastQuery = ""
    private var lastAccents = true // diferenciar acentos na busca
    private var hlAccents = true
    private var lastWhole = false // só palavras inteiras
    private var hlWhole = false
    private var hlPage = -1 // página com a palavra achada destacada (modo Refluxo)
    private var hlQuery = ""
    private val wsRegex = Regex("\\s+")
    private val markRegex = Regex("\\p{Mn}+")

    // ---- estado ----
    private var currentUri: Uri? = null
    private var currentKey = ""
    private var currentName = ""
    private var currentExt = ""
    private var currentFullName = ""
    private var pendingPage = -1
    private val backStack = ArrayList<Int>()
    private var lastLinkTap = 0L
    private var lastImgTap = 0L

    private var reflowMode = true
    private var night = false
    private var textSp = TEXT_DEFAULT
    private var zoom = 1f

    /** 0 = vertical contínuo, 1 = horizontal (uma página por tela, como um livro) */
    private var pageLayout = 0
    private val isBook: Boolean get() = pageLayout == 1
    /** Fotos com zoom <= 1: cada arquivo ocupa a tela toda (centralizado), no vertical também; só aparece a imagem atual. */
    private val fullPageItems: Boolean get() = isBook || (docIsImage && zoom <= 1f)

    private var rememberPage = false
    private var keepZoom = false // deste PDF: lembrar zoom/tamanho do texto e a centralização
    private var keepMode = false // deste PDF: lembrar o modo (Original/Refluxo)
    private var keepLayout = false // deste PDF: lembrar o deslizamento (Vertical/Horizontal)
    private var keepNight = false // deste PDF: lembrar Dia/Noite
    private var keepRot = false // deste PDF: lembrar a rotação da tela
    private var scanFigs = false // deste PDF: detectar figuras de PDF escaneado no Refluxo (padrão: Não)
    private var rotation = 0 // 0 = automática/padrão, 1..3 = 90°, 180°, 270° à direita
    private var barVisible = true
    private var barShownAt = 0L // quando o menu apareceu por último (toque duplo atrasado não deve acionar um botão)
    private var loadToken = 0
    private var listWidth = 0

    // ---- pinça e gestos ----
    private var scaling = false
    private var cancelSent = false
    private var pinchedRecently = false
    private var pinchFactor = 1f
    private var pinchFocusX = 0f
    private var canPanRightAtDown = false
    private var canPanLeftAtDown = false
    // posição horizontal da página ao encostar o dedo e página a virar ao soltar (deslize rápido)
    private var downScrollX = 0
    private var turnAfterUp = 0
    private var downY = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var lastTouchX = 0f
    @Volatile private var lastDownAt = 0L
    private var turnBase = -1 // página dominante na tela quando o gesto começou

    /** Faixa inferior: do topo do botão de página (se aparecer) até a base da tela, no mínimo 1/13 da altura. */
    private val inBottomZone: Boolean
        get() {
            val h = root.height
            val btn = if (indBox.visibility == View.VISIBLE && indBox.height > 0 && barVisible) h - (indBox.top + pageIndicator.top) else 0
            val top = h - maxOf(h / 13, btn)
            return downY >= top || lastTouchY >= top
        }

    /** Faixa da lateral direita nos dois formatos (1/10 da largura, no mínimo 36 dp). */
    private val inSideStrip: Boolean
        get() {
            val w = root.width
            if (w <= 0) return false
            val left = w - maxOf(w / 10, dp(36))
            return downX >= left && lastTouchX >= left
        }

    /**
     * Deslize forte: rápido (900 dp/s ou mais) E longo (o dedo andou pelo menos 25% da tela naquele
     * sentido). Só ele faz a página andar uma tela inteira; os demais a fazem correr só um pouco.
     */
    private fun strongSwipe(velocity: Float, vertical: Boolean): Boolean {
        val dist = if (vertical) lastTouchY - downY else lastTouchX - downX
        val screen = if (vertical) list.height else root.width
        return abs(velocity) >= SWIPE_FAST_DP * resources.displayMetrics.density &&
            abs(dist) >= screen * SWIPE_LONG_FRACTION
    }

    /** Quanto a página corre sozinha num deslize fraco: proporcional à velocidade, no máximo 30% da tela. */
    private fun gentleStep(velocity: Float, screen: Int): Int {
        val d = minOf(abs(velocity) * 0.15f, screen * 0.3f).toInt()
        return if (velocity > 0) d else -d
    }

    /** Destino de um deslize dentro da página. Faixa estreita: vai ao limite. Área grande: uma tela ou só um pouco. */
    private fun planFling(
        v: Int, cur: Int, start: Int, max: Int, screen: Int, vertical: Boolean, toLimit: Boolean
    ): Pair<Int, Long> = when {
        toLimit -> Pair(if (v > 0) max else 0, 320L)
        strongSwipe(v.toFloat(), vertical) -> Pair((start + if (v > 0) screen else -screen).coerceIn(0, max), 260L)
        else -> Pair((cur + gentleStep(v.toFloat(), screen)).coerceIn(0, max), 600L)
    }

    /** Formato vertical: quanto falta para o limite da página no sentido do deslize (0 = já está nele). */
    private fun roomToLimit(dir: Int, pos: Int): Int {
        val v = lm().findViewByPosition(pos) ?: return 0
        val d = if (dir > 0) v.bottom - list.height else v.top - pageTopY()
        return if ((dir > 0 && d <= dp(6)) || (dir < 0 && d >= -dp(6))) 0 else d
    }

    private fun gentleScroll(velocity: Float, room: Int) {
        val step = gentleStep(velocity, list.height)
        if (step == 0) return
        snapAfterFling = false
        alignTarget = -1
        list.smoothScrollBy(0, if (room > 0) minOf(step, room) else maxOf(step, room),
            android.view.animation.DecelerateInterpolator(1.5f), 600)
    }

    /** Zona do gesto: se o dedo encostou OU está na faixa inferior (último 1/13), o deslize corre várias páginas; senão troca uma só. */
    private val dragTopZone: Boolean
        get() {
            if (inRightStrip) return false // faixa da direita (só no formato vertical): também corre várias páginas
            return !inBottomZone
        }

    /** Faixa da lateral direita (1/10 da largura, no mínimo 36 dp): no formato vertical o deslize corre várias páginas, como na zona inferior. */
    private val inRightStrip: Boolean
        get() {
            if (isBook) return false
            val w = root.width
            if (w <= 0) return false
            val left = w - maxOf(w / 10, dp(36))
            return downX >= left && lastTouchX >= left
        }

    private fun dominantPos(): Int {
        val n = list.adapter?.itemCount ?: 0
        if (n == 0 || list.layoutManager == null) return -1
        val first = lm().findFirstVisibleItemPosition()
        if (first < 0) return -1
        val v = lm().findViewByPosition(first) ?: return first
        val shown = if (isBook) v.right else v.bottom
        val size = if (isBook) list.width else list.height
        return (if (shown < size * 0.5f) first + 1 else first).coerceIn(0, n - 1)
    }

    /** Nos 12/13 superiores, qualquer arrasto troca exatamente uma página (Refluxo; Original sem zoom). */
    private fun oneTurnRule(): Boolean =
        dragTopZone && !scaling && !pinchedRecently && !selGesture && !selDragging &&
            !lockOn() && (reflowMode || zoom <= 1f) && originPos >= 0 &&
            list.layoutManager != null && (list.adapter?.itemCount ?: 0) > 0 && turnBase >= 0

    /** Vai para a página seguinte (+1) ou anterior (-1) à página em que o arrasto começou, alinhada. */
    private fun swipeTurn(dir: Int, velocity: Float = 0f) {
        try {
            swipeTurnImpl(dir, velocity)
        } catch (e: Throwable) {
            try { snapToNearestPage() } catch (_: Throwable) {}
        }
    }

    /**
     * Formato vertical: se a página é mais alta que a tela e ainda não chegou ao limite no sentido do deslize,
     * o deslize só a leva até esse limite (base, para avançar; topo, para recuar). Retorna true se tratou.
     */
    private var vDownPos = -1 // posição do primeiro item visível ao encostar o dedo (formato vertical)
    private var vDownTop = 0 // e onde estava o topo dele

    private fun scrollToPageLimit(dir: Int, base: Int, byScreen: Boolean = false): Boolean {
        val v = lm().findViewByPosition(base) ?: return false
        val tol = dp(6)
        val d = if (dir > 0) v.bottom - list.height else v.top - pageTopY()
        if ((dir > 0 && d <= tol) || (dir < 0 && d >= -tol)) return false
        snapAfterFling = false
        alignTarget = -1
        // com zoom: cada deslize rápido anda uma tela, contada de onde o dedo encostou (o arrasto já andou parte dela);
        // só o último trecho (no máximo uma tela) vai direto ao limite da página
        val screen = list.height
        var step = d
        if (byScreen) {
            val dv = if (vDownPos >= 0) lm().findViewByPosition(vDownPos) else null
            // quanto a lista já andou, no sentido do deslize, desde que o dedo encostou
            val moved = if (dv != null) (if (dir > 0) vDownTop - dv.top else dv.top - vDownTop).coerceAtLeast(0) else 0
            val dBase = abs(d) + moved // distância até o limite, medida do ponto de partida
            val total = if (dBase > screen) screen else dBase
            val rest = (total - moved).coerceAtLeast(0)
            step = if (d > 0) rest else -rest
            if (step == 0) return true
        }
        list.smoothScrollBy(0, step, null, if (byScreen && abs(step) > screen / 3) 260 else 180)
        return true
    }

    private fun swipeTurnImpl(dir: Int, velocity: Float) {
        val count = list.adapter?.itemCount ?: 0
        if (count <= 0) return
        val t = (turnBase + dir).coerceIn(0, count - 1)
        list.stopScroll()
        // página mais alta que a tela e ainda não no limite: deslize forte anda uma tela, fraco só um pouco
        if (!isBook) {
            val room = roomToLimit(dir, turnBase)
            if (room != 0) {
                if (strongSwipe(velocity, vertical = true)) scrollToPageLimit(dir, turnBase, true)
                else gentleScroll(velocity, room)
                return
            }
        }
        if (t == turnBase) {
            snapToNearestPage()
            return
        }
        if (!isBook) {
            if (reflowMode && !pagesComplete) {
                glideToPage(t)
                return
            }
            val tv = lm().findViewByPosition(t)
            if (tv != null) slideBy(0, tv.top - entryTop(tv), t, false) else turnTo(t)
            return
        }
        val first = lm().findFirstVisibleItemPosition()
        val v0 = lm().findViewByPosition(first)
        if (v0 != null) slideBy(v0.left + (t - first) * list.width, 0, t, true) else turnTo(t)
        if (reflowMode) hScroll.scrollTo(0, 0)
    }
    private var snapAfterFling = false
    private var dragAcc = 0 // quanto o dedo arrastou a lista neste gesto (sentido das páginas)
    private var flingSeen = false
    private var originPos = -1 // página que estava na tela quando o gesto começou
    private var snapStartOff = 0 // posição da página do topo/esquerda ao encostar o dedo (px)
    // Original + horizontal com zoom: quanto o dedo foi além da borda da página ampliada (px, com sinal)
    private var overAcc = 0f
    private var overLastX = 0f
    private var overInvalid = false
    private var axisDecided = false // este gesto já foi classificado (vertical ou horizontal)
    private var verticalLock = false // gesto vertical numa página alta (troca horizontal): não troca de página
    // posição horizontal (centralização) do modo Original, guardada ao ir para o Refluxo
    private var origScrollX = 0

    // ---- views ----
    private lateinit var root: FrameLayout
    private lateinit var hScroll: HorizontalScrollView
    private lateinit var list: RecyclerView
    private lateinit var bar: LinearLayout
    private lateinit var status: TextView
    private lateinit var pageIndicator: TextView
    private lateinit var loadIndicator: TextView
    private lateinit var indBox: LinearLayout
    private var scanUri: Uri? = null // medição das páginas do modo Original em andamento (pode ser retomada)
    private var scanArr = ArrayList<IntArray>()
    private var scanNext = 1 // primeira página ainda não medida
    private var sizesUri: Uri? = null // arquivo a que pertence a lista [sizes] (número de páginas já conhecido)
    private var origScanUri: Uri? = null // PDF cujo tamanho de todas as páginas (modo Original) já foi medido
    private var origScanSizes: ArrayList<IntArray>? = null
    @Volatile private var loadPct = -1 // progresso do carregamento do arquivo (0..99 visível; <0 ou >=100 escondido)
    private lateinit var modeBtn: Button
    private lateinit var openBtn: Button
    private lateinit var themeBtn: Button
    private lateinit var layoutBtn: Button
    private lateinit var imgSwitchBtn: Button // fotos: Troca Vertical/Horizontal
    private lateinit var reopenCurBtn: Button
    private lateinit var ocrBtn: Button
    private lateinit var reopenLastBtn: Button
    private var prevSessionImg: String? = null // última foto vista antes de o aplicativo ser fechado
    private var lastImgSaved: String? = null
    private lateinit var settingsBtn: Button
    private val buttons = ArrayList<Button>()
    private lateinit var closeBtn: Button // "Fechar" (tela inicial, canto inferior direito do botão grande)
    private lateinit var txtBtn: Button // "TXT" (tela inicial, canto superior direito do botão grande)
    private var txtHome = false // tela inicial do TXT: só Abrir (arquivos .txt) e Novo
    private lateinit var topBtn: Button // faixa fina no alto: "Tela inicial do aplicativo" / "Voltar para a tela anterior"
    private lateinit var recentBtn: Button // faixa fina abaixo do botão grande (só na tela inicial)
    private var recentOpen = false // a janela dos últimos documentos está aberta (o botão acima some)
    private var lastDocUri: Uri? = null // documento de que se saiu pela "Tela inicial do aplicativo" (nesta sessão)
    private lateinit var newBtn: Button // "Novo" (só TXT, 1ª fileira)
    private lateinit var editBtn: Button // "Editar" (só TXT, 2ª fileira)
    private lateinit var controller: WindowInsetsControllerCompat
    private val snapHelper = PagerSnapHelper()

    private val reflowAdapter = ReflowAdapter()
    private val imageAdapter = ImageAdapter()

    private val invertFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                -0.86f, 0f, 0f, 0f, 220f,
                0f, -0.86f, 0f, 0f, 220f,
                0f, 0f, -0.86f, 0f, 220f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )

    /** Seletor de arquivos que também pede permissão de gravação (necessária para salvar a edição de um TXT). */
    private class OpenDocRW(private val pkg: () -> String?) : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: android.content.Context, input: Array<String>): Intent =
            super.createIntent(context, input).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            ).also { i -> pkg()?.let { i.setPackage(it) } }
    }

    /** Criar documento, podendo dirigir o pedido a um gerenciador de arquivos específico. */
    private class CreateDocPkg(mime: String, private val pkg: () -> String?) : ActivityResultContracts.CreateDocument(mime) {
        override fun createIntent(context: android.content.Context, input: String): Intent =
            super.createIntent(context, input).also { i -> pkg()?.let { i.setPackage(it) } }
    }

    /** Gerenciador escolhido para o próximo pedido (null = o padrão do sistema). */
    private var mgrPkg: String? = null

    private val picker = registerForActivityResult(OpenDocRW { mgrPkg }) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
            chooseWhereToOpen(uri)
        }
    }

    /** Com um PDF já aberto, pergunta se o novo vai para outra janela ou substitui o desta. */
    private fun chooseWhereToOpen(uri: Uri) {
        if (currentUri == null || currentUri == uri) {
            open(uri)
            return
        }
        val canNew = liveWindows < MAX_WINDOWS
        val b = AlertDialog.Builder(this)
            .setTitle("Abrir este arquivo:")
            .setMessage(
                if (canNew) "Em uma nova janela, o arquivo atual continua aberto. Nesta janela, o arquivo atual é " +
                    "fechado (as configurações dele ficam guardadas)."
                else "Já há $MAX_WINDOWS arquivos abertos. Para abrir outro, ele substitui o desta janela " +
                    "(as configurações do atual ficam guardadas), ou feche uma das outras janelas."
            )
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("Nesta janela") { _, _ ->
                savePage(true)
                saveCenter(true)
                open(uri)
            }
        if (canNew) b.setPositiveButton("Nova janela") { _, _ -> openInNewWindow(uri) }
        b.show()
    }

    private fun openInNewWindow(uri: Uri) {
        val i = Intent(this, MainActivity::class.java).apply {
            data = uri
            putExtra(EXTRA_NEW_WINDOW, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        try {
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir a nova janela.", Toast.LENGTH_LONG).show()
        }
    }

    // toque no centro mostra/esconde a barra; deslize rápido para os lados vira a página
    private val tapDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // um link acabou de ser tocado: não alterna a barra
                if (SystemClock.uptimeMillis() - lastLinkTap < 700) return false
                if (SystemClock.uptimeMillis() - lastImgTap < 700) return false // toque numa figura abre o visualizador
                if (SystemClock.uptimeMillis() - tripleAt < 700 || tripleArmed) return false // 3º toque já trocou o modo
                if (overOverlay(e)) return false
                val w = root.width
                val h = root.height
                if (e.x > w * 0.25f && e.x < w * 0.75f && e.y > h * TAP_TOP && e.y < h * TAP_BOTTOM) {
                    toggleBar()
                    return true
                }
                // toque perto da borda direita (na faixa do meio): próxima página; esquerda: anterior
                if (e.y > h * TAP_TOP && e.y < h * TAP_BOTTOM) {
                    if (e.x >= w * 0.75f) {
                        pageStep(+1)
                        return true
                    }
                    if (e.x <= w * 0.25f) {
                        pageStep(-1)
                        return true
                    }
                }
                return false
            }

            // toques rápidos seguidos na borda viravam "toque duplo" e a página não trocava:
            // guarda o lado do primeiro toque e troca uma página por toque
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                lastEdgeDir = edgeDir(e.x, e.y)
                lastEdgeTime = SystemClock.uptimeMillis()
                return false
            }

            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (e.actionMasked != MotionEvent.ACTION_UP || overOverlay(e)) return false
                val d = edgeDir(e.x, e.y)
                if (d == 0) return false
                val n = if (lastEdgeDir == d && SystemClock.uptimeMillis() - lastEdgeTime < 800) 2 else 1
                // depois do toque ser tratado (um link tocado não deve virar a página)
                root.post {
                    if (SystemClock.uptimeMillis() - lastLinkTap >= 700) pageStep(d * n)
                }
                return false
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                // dois toques rápidos no centro: PDF alterna entre Original e Refluxo; demais formatos sobem o zoom
                if (currentUri == null || overOverlay(e)) return false
                if (SystemClock.uptimeMillis() - lastLinkTap < 700) return false
                val w = root.width
                val h = root.height
                if (e.x > w * 0.25f && e.x < w * 0.75f && e.y > h * TAP_TOP && e.y < h * TAP_BOTTOM) {
                    // dois toques aumentam o zoom um nível em todos os formatos; no PDF espera-se um possível
                    // terceiro toque (que troca Original/Refluxo) antes de aplicar o zoom
                    if (isPdfDoc() || docIsOdt) {
                        cancelDblZoom()
                        val r = Runnable { dblZoomPending = null; changeSize(+1) }
                        dblZoomPending = r
                        dblTime = SystemClock.uptimeMillis()
                        root.postDelayed(r, TRIPLE_WINDOW)
                    } else {
                        changeSize(+1, coarse = true)
                    }
                    return true
                }
                return false
            }

            // troca de página por deslize desativada: só o toque nas bordas troca de página
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean = false
        }).also {
            // toque um pouco demorado não vira "toque longo" (que cancelava o toque lateral no Refluxo)
            it.setIsLongpressEnabled(false)
        }
    }

    /** O toque caiu sobre o menu, o número da página ou a barra de seleção: não é toque na página. */
    private fun overOverlay(e: MotionEvent): Boolean {
        val loc = IntArray(2)
        for (v in listOfNotNull<View>(bar, pageIndicator, loadIndicator, selBar, instrPanel)) {
            if (v.visibility != View.VISIBLE || v.width == 0) continue
            v.getLocationOnScreen(loc)
            if (e.rawX >= loc[0] && e.rawX <= loc[0] + v.width &&
                e.rawY >= loc[1] && e.rawY <= loc[1] + v.height
            ) return true
        }
        return false
    }

    private var lastEdgeDir = 0
    private var lastEdgeTime = 0L

    private fun isPdfDoc() = currentUri != null && !docIsComic && !docIsEpub && !docIsDocx && !docIsDoc

    // três toques rápidos no centro (só PDF): alterna Original/Refluxo
    private val TRIPLE_WINDOW = 380L
    private var dblZoomPending: Runnable? = null
    private var dblTime = 0L
    private var tripleArmed = false
    private var tripleAt = 0L

    private fun cancelDblZoom() {
        dblZoomPending?.let { root.removeCallbacks(it) }
        dblZoomPending = null
    }

    /** +1 toque na borda direita, -1 na esquerda (faixa vertical válida), 0 fora delas. */
    private fun edgeDir(x: Float, y: Float): Int {
        val w = root.width
        val h = root.height
        if (y <= h * TAP_TOP || y >= h * TAP_BOTTOM) return 0
        return when {
            x >= w * 0.75f -> 1
            x <= w * 0.25f -> -1
            else -> 0
        }
    }

    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                scaling = true
                cancelSent = false
                pinchFactor = 1f
                pinchFocusX = d.focusX
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                pinchFocusX = d.focusX
                if (reflowMode) {
                    textSp = (textSp * d.scaleFactor).coerceIn(TEXT_MIN, TEXT_MAX)
                    reflowAdapter.applyTextSizeToVisible()
                } else {
                    val target = (zoom * pinchFactor * d.scaleFactor).coerceIn(ZOOM_MIN, zoomMax())
                    pinchFactor = target / zoom
                    hScroll.pivotX = d.focusX
                    hScroll.pivotY = d.focusY
                    hScroll.scaleX = pinchFactor
                    hScroll.scaleY = pinchFactor
                }
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                scaling = false
                pinchedRecently = true
                if (reflowMode) {
                    saveDocSettings()
                    reflowAdapter.notifyDataSetChanged()
                    updatePageIndicator()
                } else {
                    val f = pinchFactor
                    hScroll.scaleX = 1f
                    hScroll.scaleY = 1f
                    pinchFactor = 1f
                    if (abs(f - 1f) > 0.01f) setZoom(zoom * f, pinchFocusX)
                }
            }
        }).also { it.isQuickScaleEnabled = false }
    }

    /** Há alguma palavra/trecho do texto marcado (seleção do Android)? */
    private fun anyTextSelection(v: View = list): Boolean {
        if (v === list && (selA >= 0 || selDragging)) return true // seleção do modo Original
        if (v is LinkTextView) return v.hasSelection()
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) if (anyTextSelection(v.getChildAt(i))) return true
        }
        return false
    }

    private var selGesture = false // o gesto atual começou com texto marcado
    private var selDownX = 0f
    private var selDownY = 0f

    /** Desfaz a marcação de texto (Refluxo/EPUB/DOCX) em qualquer lugar da lista. */
    private fun clearTextMarking(v: View = list) {
        if (v is LinkTextView) {
            if (v.hasSelection()) v.clearMarking()
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) clearTextMarking(v.getChildAt(i))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        lastTouchY = ev.y
        lastTouchX = ev.x
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            offSeq++ // um toque do usuário cancela o ajuste da altura lembrada
            offPending = false
            // formato vertical: guarda onde a lista estava ao encostar o dedo (o passo de uma tela conta a partir daí)
            vDownPos = -1
            try {
                if (!isBook && list.layoutManager != null && (list.adapter?.itemCount ?: 0) > 0) {
                    val f0 = lm().findFirstVisibleItemPosition()
                    val fv = if (f0 >= 0) lm().findViewByPosition(f0) else null
                    if (fv != null) { vDownPos = f0; vDownTop = fv.top }
                }
            } catch (_: Throwable) { vDownPos = -1 }
            downX = ev.x
            lastDownAt = SystemClock.uptimeMillis()
            // com texto marcado, o toque (nas bordas ou no centro) só desfaz a marcação: não vira página nem mexe na barra
            selGesture = anyTextSelection()
            selDownX = ev.x
            selDownY = ev.y
            if (selGesture) lastLinkTap = SystemClock.uptimeMillis()
            cancelComicFling()
            pinchedRecently = false
            canPanRightAtDown = hScroll.canScrollHorizontally(1)
            canPanLeftAtDown = hScroll.canScrollHorizontally(-1)
            downScrollX = hScroll.scrollX
            turnAfterUp = 0
            overAcc = 0f
            overLastX = ev.x
            overInvalid = false
            downY = ev.y
            turnBase = dominantPos()
            snapAfterFling = false // tocar na tela interrompe a corrida: sem encaixe
            alignTarget = -1
            glideSeq++ // e cancela as conferências de chegada de um salto em andamento
            focusLock = -1
            resumeUi()
            snapStartOff = 0
            dragAcc = 0
            flingSeen = false
            originPos = if (list.layoutManager != null) lm().findFirstVisibleItemPosition() else -1
            if (list.layoutManager != null && (list.adapter?.itemCount ?: 0) > 0) {
                val v0 = lm().findViewByPosition(lm().findFirstVisibleItemPosition())
                if (v0 != null) snapStartOff = if (isBook) v0.left else v0.top - list.paddingTop
            }
        }
        if (ev.pointerCount > 1) overInvalid = true
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            axisDecided = false
            releaseVerticalLock()
        } else if (ev.actionMasked == MotionEvent.ACTION_MOVE && !axisDecided) {
            lockVerticalIfNeeded(ev)
        }
        if (docIsImage) {
            // foto: tocar e segurar abre as informações do arquivo
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    imgLpFired = false
                    root.removeCallbacks(imgLpRun)
                    if (!overOverlay(ev)) root.postDelayed(imgLpRun, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE ->
                    if (ev.pointerCount > 1 || abs(ev.x - selDownX) > dp(12) || abs(ev.y - selDownY) > dp(12)) root.removeCallbacks(imgLpRun)
                MotionEvent.ACTION_POINTER_DOWN -> root.removeCallbacks(imgLpRun)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    root.removeCallbacks(imgLpRun)
                    if (imgLpFired) lastLinkTap = SystemClock.uptimeMillis() // soltar o dedo não vira toque na página
                }
            }
        }
        scaleDetector.onTouchEvent(ev)
        if (scaling) {
            // o detector de toque não pode ficar com um gesto "pela metade" (isso fazia o
            // toque lateral seguinte falhar até que um deslize o reiniciasse)
            if (!cancelSent) {
                val tc = MotionEvent.obtain(ev)
                tc.action = MotionEvent.ACTION_CANCEL
                tapDetector.onTouchEvent(tc)
                tc.recycle()
            }
            // durante a pinça, o resto da tela não recebe os toques
            if (!cancelSent) {
                cancelSent = true
                val c = MotionEvent.obtain(ev)
                c.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(c)
                c.recycle()
            }
            return true
        }
        // tocar e segurar marca uma palavra durante o toque: ao soltar, o detector de toque confirma o "toque simples"
        // na hora, então o bloqueio precisa estar valendo ANTES de ele ver o ACTION_UP
        if (ev.actionMasked == MotionEvent.ACTION_UP && (selGesture || anyTextSelection())) {
            lastLinkTap = SystemClock.uptimeMillis()
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            tripleArmed = false
            if (dblZoomPending != null && SystemClock.uptimeMillis() - dblTime < TRIPLE_WINDOW && (isPdfDoc() || docIsOdt) && !overOverlay(ev)) {
                cancelDblZoom() // terceiro toque: não aplica o zoom dos dois toques
                tripleArmed = true
            }
        } else if (ev.actionMasked == MotionEvent.ACTION_UP && tripleArmed) {
            tripleArmed = false
            tripleAt = SystemClock.uptimeMillis()
            root.post { toggleMode() }
        } else if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            tripleArmed = false
        }
        tapDetector.onTouchEvent(ev)
        val zoomedBook = isBook && !reflowMode && zoom > 1f && !lockOn()
        if (zoomedBook) {
            // arrasto para os lados com zoom: as páginas formam uma "faixa" contínua (ver handleStrip)
            when (handleStrip(ev)) {
                1 -> return true
                2 -> {
                    val c = MotionEvent.obtain(ev)
                    c.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(c)
                    c.recycle()
                    return true
                }
            }
        }
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) releaseVerticalLock()
        if (ev.actionMasked == MotionEvent.ACTION_UP && selGesture && !overOverlay(ev) &&
            ev.eventTime - ev.downTime < 400 &&
            abs(ev.x - selDownX) < dp(12) && abs(ev.y - selDownY) < dp(12)
        ) {
            // toque simples com texto marcado: desfaz a marcação mesmo onde não há texto (o TextView só desfaz sobre o próprio texto)
            clearTextMarking()
            if (selA >= 0) clearSelection()
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP && (selGesture || anyTextSelection())) {
            // tocar e segurar para marcar uma palavra (ou tocar para desmarcar): não troca a página
            lastLinkTap = SystemClock.uptimeMillis()
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP && !flingSeen && dragAcc != 0 && oneTurnRule()) {
            // 12/13 superiores, arrasto lento: troca só uma página (se andou um mínimo)
            if (abs(dragAcc) >= dp(24)) swipeTurn(if (dragAcc > 0) 1 else -1) else snapToNearestPage()
        } else if (ev.actionMasked == MotionEvent.ACTION_UP && !flingSeen && isBook && !(!reflowMode && zoom > 1f) &&
            dragAcc != 0 && list.layoutManager != null
        ) {
            // soltou o dedo devagar (sem deslize rápido): só vira a página se arrastou o bastante
            if (abs(dragAcc) >= swipeNeeded()) snapToNearestPage() else returnToOrigin()
        }
        if (turnAfterUp != 0 && ev.actionMasked == MotionEvent.ACTION_UP) {
            // deslize rápido: desfaz o pequeno deslocamento do arrasto e cancela a inércia,
            // para a próxima página entrar na mesma posição horizontal
            turnAfterUp = 0
            val x = downScrollX
            hScroll.fling(0)
            hScroll.scrollTo(x, 0)
            hScroll.post { hScroll.scrollTo(x, 0) }
        }
        return handled
    }

    /**
     * Troca horizontal com página mais alta que a tela: o gesto só conta como troca de página se for
     * mais horizontal do que vertical (até 45 graus de inclinação). Caso contrário ele apenas rola a
     * página para cima/baixo até soltar o dedo. A faixa inferior (várias páginas) não muda.
     */
    private fun lockVerticalIfNeeded(ev: MotionEvent) {
        val dx = abs(ev.x - selDownX)
        val dy = abs(ev.y - selDownY)
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        if (maxOf(dx, dy) <= slop) return // ainda não dá para saber a direção
        axisDecided = true
        if (!isBook || dx >= dy || !dragTopZone || selDragging) return
        if (list.layoutManager == null || (list.adapter?.itemCount ?: 0) == 0) return
        val page = lm().findViewByPosition(currentPage()) as? ScrollView ?: return
        if (!page.canScrollVertically(1) && !page.canScrollVertically(-1)) return // cabe na tela: como antes
        verticalLock = true
        stripTracking = false
        (list.layoutManager as? PagerLayoutManager)?.userScrollEnabled = false
    }

    private fun releaseVerticalLock() {
        if (!verticalLock) return
        verticalLock = false
        lockPaging()
    }

    // ------------------------------------------------------------------ faixa contínua (Original + horizontal + zoom)

    private var stripTracking = false
    private var stripActive = false
    private var stripDownX = 0f
    private var stripDownY = 0f
    private var stripLastX = 0f
    private var stripS = 0f
    private var stripVt: android.view.VelocityTracker? = null
    private var stripAnim: android.animation.ValueAnimator? = null
    private var stripStartPage = -1 // página no meio da tela quando o gesto começou
    private var stripBase = 0f // posição na faixa quando o arrasto começou

    /**
     * Com zoom no formato horizontal, as páginas formam uma faixa contínua: o arrasto anda dentro da
     * página e segue direto para a próxima, e o deslize rápido corre várias páginas conforme a
     * velocidade (como no formato vertical). Ao parar entre duas páginas, encaixa na mais próxima,
     * centralizada. Retorna 0 = deixa o gesto seguir, 1 = tratado aqui, 2 = tratado, e os demais
     * recebem um cancelamento (o arrasto passou a ser nosso).
     */
    private fun handleStrip(ev: MotionEvent): Int {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stripAnim?.cancel() // tocar na tela interrompe a corrida
                stripAnim = null
                stripActive = false
                stripTracking = !selDragging
                stripStartPage = run {
                    val s0 = currentStrip()
                    val l0 = list.width.toFloat()
                    if (s0 == null || l0 <= 0f) -1 else kotlin.math.floor((s0 + hScroll.width / 2f) / l0).toInt()
                }
                stripDownX = ev.x
                stripDownY = ev.y
                stripVt?.recycle()
                stripVt = android.view.VelocityTracker.obtain().also { it.addMovement(ev) }
                return 0
            }
            MotionEvent.ACTION_MOVE -> {
                stripVt?.addMovement(ev)
                if (!stripActive) {
                    if (!stripTracking || ev.pointerCount > 1 || selDragging) return 0
                    val dx = ev.x - stripDownX
                    val dy = ev.y - stripDownY
                    val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                    // na faixa inferior o polegar faz um arco: basta ser mais horizontal do que vertical
                    val bias = if (inBottomZone) 1f else 2f
                    if (abs(dx) > slop && abs(dx) > bias * abs(dy)) {
                        val s0 = currentStrip() ?: return 0
                        stripS = s0
                        stripBase = s0 // onde estava ao começar o arrasto: o passo de uma tela conta a partir daqui
                        stripLastX = ev.x
                        stripActive = true
                        return 2
                    }
                    return 0
                }
                if (ev.pointerCount > 1) return 1
                stripS -= ev.x - stripLastX
                stripLastX = ev.x
                applyStrip()
                return 1
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val vt = stripVt
                stripVt = null
                stripTracking = false
                if (!stripActive) {
                    vt?.recycle()
                    return 0
                }
                stripActive = false
                var vx = 0f
                if (vt != null) {
                    vt.addMovement(ev)
                    vt.computeCurrentVelocity(1000)
                    vx = vt.xVelocity
                    vt.recycle()
                }
                if (ev.actionMasked == MotionEvent.ACTION_CANCEL) vx = 0f
                flingStrip(-vx)
                return 1
            }
        }
        return if (stripActive) 1 else 0
    }

    /** Posição atual na faixa (borda esquerda da janela), a partir do estado da lista e da rolagem lateral. */
    private fun currentStrip(): Float? {
        val n = list.adapter?.itemCount ?: 0
        if (n == 0 || list.width <= 0) return null
        val l = list.width.toFloat()
        val w = hScroll.width.toFloat()
        val p0 = lm().findFirstVisibleItemPosition()
        if (p0 < 0) return null
        val v = lm().findViewByPosition(p0) ?: return null
        val rem = (-v.left).coerceAtLeast(0)
        return if (rem <= 1) p0 * l + hScroll.scrollX else p0 * l + rem + (l - w)
    }

    /** Aplica [stripS]: página (e deslocamento entre duas páginas) na lista e posição lateral na rolagem. */
    private fun applyStrip() {
        val n = list.adapter?.itemCount ?: 0
        if (n == 0 || list.width <= 0) return
        val l = list.width.toFloat()
        val w = hScroll.width.toFloat()
        val maxS = (n * l - w).coerceAtLeast(0f)
        stripS = stripS.coerceIn(0f, maxS)
        val p = kotlin.math.floor(stripS / l).toInt().coerceIn(0, n - 1)
        val right = stripS + w
        val rem: Float
        val x: Float
        if (right <= (p + 1) * l + 0.5f) {
            rem = 0f
            x = stripS - p * l
        } else {
            rem = right - (p + 1) * l
            x = l - w
        }
        hScroll.scrollTo(x.toInt().coerceAtLeast(0), 0)
        lm().scrollToPositionWithOffset(p, -rem.toInt())
    }

    private fun flingStrip(v: Float) {
        // área grande: qualquer deslize com inércia move a página; faixa estreita: várias páginas, como antes
        val largeArea = dragTopZone && stripStartPage >= 0 && !selGesture
        if (abs(v) < 50f * resources.displayMetrics.density) {
            snapStrip()
            return
        }
        if (dragTopZone && stripStartPage >= 0 && !selGesture) {
            // 12/13 superiores: o deslize rápido leva só à página vizinha
            val n = list.adapter?.itemCount ?: 0
            val l = list.width.toFloat()
            val w = hScroll.width.toFloat()
            val maxS = (n * l - w).coerceAtLeast(0f)
            val p0 = stripStartPage
            val fwd = v > 0
            val tolS = dp(6).toFloat()
            // página mais larga que a tela: cada deslize anda uma tela (contada de onde o dedo começou, sem somar o arrasto);
            // o último trecho (no máximo uma tela) vai direto à borda da página; o deslize seguinte troca de página
            val limit = if (fwd) (p0 + 1) * l - w else p0 * l
            val base = stripBase.coerceIn(0f, maxS)
            val atLimit = if (fwd) base >= limit - tolS else base <= limit + tolS
            val remain = if (fwd) limit - base else base - limit
            if (l > w + 1f && !atLimit && !strongSwipe(v, vertical = false)) {
                // deslize fraco: corre só um pouco, sem passar da borda da página
                val lo = (p0 * l).coerceIn(0f, maxS)
                val hi = ((p0 + 1) * l - w).coerceIn(lo, maxS)
                val soft = (stripS + gentleStep(v, hScroll.width)).coerceIn(lo, hi)
                runStripAnim(stripS, soft, 600L, android.view.animation.DecelerateInterpolator(1.5f)) { snapStrip() }
                return
            }
            val to = if (l > w + 1f && !atLimit) {
                if (remain > w) (if (fwd) base + w else base - w).coerceIn(0f, maxS)
                else limit.coerceIn(0f, maxS)
            } else (((p0 + (if (fwd) 1 else -1)).coerceIn(0, n - 1)) * l).coerceIn(0f, maxS)
            runStripAnim(stripS, to, 260L, android.view.animation.DecelerateInterpolator(2f)) { snapStrip() }
            return
        }
        val dist = v * VERTICAL_FLING_SECONDS
        val ms = (600f + abs(v) * 0.15f).coerceAtMost(2500f).toLong()
        val from = stripS
        runStripAnim(from, from + dist, ms, android.view.animation.DecelerateInterpolator(2f)) { snapStrip() }
    }

    private fun runStripAnim(
        from: Float, to: Float, ms: Long, ip: android.animation.TimeInterpolator, done: () -> Unit
    ) {
        stripAnim?.cancel()
        val a = android.animation.ValueAnimator.ofFloat(from, to)
        a.duration = ms
        a.interpolator = ip
        a.addUpdateListener {
            stripS = it.animatedValue as Float
            applyStrip()
        }
        var cancelled = false
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: android.animation.Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (!cancelled) done()
            }
        })
        stripAnim = a
        a.start()
    }

    /** Parou entre duas páginas: encaixa na mais próxima, alinhada à borda da tela (mesmo zoom). */
    private fun snapStrip() {
        val n = list.adapter?.itemCount ?: 0
        if (n == 0 || list.width <= 0) return
        val l = list.width.toFloat()
        val w = hScroll.width.toFloat()
        val p = kotlin.math.floor(stripS / l).toInt().coerceIn(0, n - 1)
        val straddle = stripS + w > (p + 1) * l + 1f && p < n - 1
        val pt = kotlin.math.floor((stripS + w / 2f) / l).toInt().coerceIn(0, n - 1)
        // trocou de página pelo deslize (mesmo parando dentro da página nova, sem cruzar duas):
        // o canto superior esquerdo da página vai ao canto superior esquerdo da tela
        val changed = stripStartPage >= 0 && pt != stripStartPage
        if (!changed && !straddle) {
            updatePageIndicator()
            saveCenter()
            return
        }
        // sem trocar de página e com zoom: volta à borda da página (direita ou esquerda) em vez de centralizar,
        // para a borda lateral da página não ficar recuada em relação à borda da tela
        val target = when {
            changed -> pt * l + (if (docIsImage) ((l - w) / 2f).coerceAtLeast(0f) else 0f) // fotos entram centralizadas
            l > w + 1f -> if (pt == p) p * l + (l - w) else pt * l
            else -> pt * l + ((l - w) / 2f).coerceAtLeast(0f)
        }
        val finish = {
            if (changed && docIsImage) {
                stripStartPage = pt
                centerImageIfNew()
            } else if (changed) {
                stripStartPage = pt
                // a página pode ainda não estar na lista: repete até o topo da rolagem vertical dela zerar
                for (d in longArrayOf(0, 80, 200, 450)) {
                    list.postDelayed({
                        (lm().findViewByPosition(pt) as? ScrollView)?.scrollTo(0, 0)
                    }, d)
                }
            }
            updatePageIndicator()
            saveCenter()
        }
        if (abs(stripS - target) < 1f) finish() else
            runStripAnim(stripS, target, 160L, android.view.animation.DecelerateInterpolator()) { finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prevSessionImg = getSharedPreferences("leitor", MODE_PRIVATE).getString("lastImgPath", null)
        PDFBoxResourceLoader.init(applicationContext)
        liveWindows++
        // várias janelas dividem a mesma memória: cada nova usa um cache de imagens menor
        bmpCache.resize((Runtime.getRuntime().maxMemory() / (6L * liveWindows)).toInt().coerceAtLeast(8 * 1024 * 1024))

        val prefs = getSharedPreferences("leitor", MODE_PRIVATE)
        night = false // todo PDF novo abre no modo Dia; o "Lembrar Dia/Noite" é por PDF (ver open)
        // todo PDF novo começa no padrão; os "Lembrar..." são guardados por PDF (ver open)
        textSp = TEXT_DEFAULT
        zoom = 1f
        reflowMode = false
        pageLayout = 1
        rememberPage = false

        // tela cheia: o app desenha atrás das barras do sistema
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT

        root = FrameLayout(this)
        // toque em área vazia (fora da página) também precisa ser "aceito": sem isso, o gesto que começa
        // onde nenhuma View o consome não segue até o fim para o detector de toques da tela
        root.isClickable = true

        list = RecyclerView(this).apply {
            layoutManager = PagerLayoutManager(this@MainActivity, LinearLayoutManager.VERTICAL)
            clipToPadding = false
            setItemViewCacheSize(2)
            // sem animação de troca: durante o processamento do Refluxo a lista é atualizada o
            // tempo todo e as animações atrapalhavam a troca de página pelo toque
            itemAnimator = null
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updatePageIndicator()
                if (rv.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) dragAcc += if (isBook) dx else dy
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    updatePageIndicator()
                    // terminou uma corrida por deslize rápido: encaixa na página mais próxima
                    if (snapAfterFling) {
                        snapAfterFling = false
                        snapToNearestPage()
                    }
                    if (alignTarget >= 0) alignToPage(alignTarget)
                    centerImageIfNew()
                }
            }
        })
        hScroll = FixedWidthScroll(this).apply {
            isHorizontalScrollBarEnabled = false
            // troca vertical com zoom: o deslize lateral anda uma tela; na faixa inferior corre até o limite
            flingPlan = { v, cur, start, max ->
                if (isBook || reflowMode || zoom <= 1f) null
                else planFling(v, cur, start, max, width, vertical = false, toLimit = inBottomZone)
            }
        }
        hScroll.addView(list, FrameLayout.LayoutParams(dp(300), ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(
            hScroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        topBtn = makeBtn(TOP_BTN_DOC) { onTopBtnTap() }
        topBtn.textSize = 11f
        topBtn.setPadding(0, 0, 0, 0)
        topBtn.minHeight = 0
        topBtn.minimumHeight = 0
        topBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)).apply { setMargins(dp(2), 0, dp(2), dp(3)) }
        bar.addView(topBtn)
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        openBtn = makeBtn("Abrir") { onOpenClick() }
        row1.addView(openBtn)
        newBtn = makeBtn("Novo") { createNewTxt() }
        newBtn.visibility = View.GONE
        row1.addView(newBtn)
        openBtnMinH = openBtn.minHeight
        modeBtn = makeBtn("") { toggleMode() }
        row1.addView(modeBtn)
        val btnMinus = makeBtn("A−") { changeSize(-1) }
        val btnPlus = makeBtn("A+") { changeSize(+1) }
        val btnOne = makeBtn("x1") { resetSize() }
        btnOne.contentDescription = "Voltar ao zoom x1"
        sizeBtns.add(btnMinus)
        sizeBtns.add(btnPlus)
        sizeBtns.add(btnOne)
        holdToRepeat(btnMinus, -1)
        holdToRepeat(btnPlus, +1)
        row1.addView(btnMinus)
        row1.addView(btnOne)
        row1.addView(btnPlus)
        themeBtn = makeBtn("") { toggleTheme() }
        row1.addView(themeBtn)
        // A−, x1, A+ e Noite um pouco mais estreitos, para caber o x1
        (btnMinus.layoutParams as LinearLayout.LayoutParams).weight = 0.75f
        (btnOne.layoutParams as LinearLayout.LayoutParams).weight = 0.65f
        (btnPlus.layoutParams as LinearLayout.LayoutParams).weight = 0.75f
        (themeBtn.layoutParams as LinearLayout.LayoutParams).weight = 0.9f
        themeBtn.textSize = 12f
        themeBtn.maxLines = 1
        themeBtn.setPadding(dp(1), 0, dp(1), 0)
        val searchBtn = makeBtn("🔍") { onSearchClick() }
        searchBtnRef = searchBtn
        (searchBtn.layoutParams as LinearLayout.LayoutParams).weight = 0.6f
        row1.addView(searchBtn)
        val toggleLock = {
            swipeLock = !swipeLock
            applySwipeLock()
            applyTheme()
            updateLabels()
        }
        swipeBtn = makeBtn("Barrar troca por deslizamento") { toggleLock() }
        (swipeBtn.layoutParams as LinearLayout.LayoutParams).weight = 1.5f
        swipeBtn.visibility = View.GONE
        row1.addView(swipeBtn)
        txtBtn = makeBtn("TXT") { createNewTxt() }
        txtBtn.textSize = 12f
        // dentro do botão grande, no alto à direita: margem esquerda negativa = largura, para sobrepor o Abrir
        txtBtn.layoutParams = LinearLayout.LayoutParams(dp(56), dp(34)).apply { setMargins(-dp(56) - dp(6), dp(4), dp(6), 0); gravity = Gravity.TOP }
        // ajuste fino: a distância do TXT à borda de cima do botão grande fica igual à da borda direita (medida na tela)
        row1.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (txtBtn.visibility == View.VISIBLE && openBtn.width > 0 && txtBtn.width > 0) {
                val side = (openBtn.right - txtBtn.right).coerceAtLeast(dp(2))
                val top = txtBtn.top - openBtn.top
                txtBtn.translationY = (side - top).toFloat()
                if (closeBtn.visibility == View.VISIBLE && closeBtn.width > 0) {
                    // canto inferior direito: mesma distância (borda de baixo e borda direita) que o TXT tem em cima e à direita
                    val want = openBtn.top + openBtn.height - side - closeBtn.height
                    closeBtn.translationY = (want - closeBtn.top).toFloat()
                }
            }
        }
        // sem o "levantar" do Abrir ao ser tocado (senão ele passa por cima do TXT e o esconde); o TXT fica sempre por cima
        openBtn.stateListAnimator = null
        openBtn.elevation = dp(2).toFloat()
        txtBtn.stateListAnimator = null
        txtBtn.elevation = dp(6).toFloat()
        txtBtn.translationZ = dp(6).toFloat()
        txtBtn.visibility = View.GONE
        row1.addView(txtBtn)
        // "Fechar": mesmo tamanho e mesmas margens do "TXT", no canto inferior direito do botão grande
        closeBtn = makeBtn("Fechar") { finish() }
        closeBtn.textSize = 12f
        closeBtn.layoutParams = LinearLayout.LayoutParams(dp(56), dp(34)).apply { setMargins(-dp(56) - dp(6), dp(4), dp(6), 0); gravity = Gravity.TOP }
        closeBtn.stateListAnimator = null
        closeBtn.elevation = dp(6).toFloat()
        closeBtn.translationZ = dp(6).toFloat()
        closeBtn.visibility = View.GONE
        row1.addView(closeBtn)
        bar.addView(row1, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rowOne = row1

        // tela inicial: faixa fina igual à do alto, com moldura, colada embaixo do botão grande
        recentBtn = makeBtn("Listar os últimos documentos abertos") { showRecentDocs() }
        recentBtn.textSize = 11f
        recentBtn.setPadding(0, 0, 0, 0)
        recentBtn.minHeight = 0
        recentBtn.minimumHeight = 0
        recentBtn.stateListAnimator = null
        recentBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)).apply { setMargins(dp(2), 0, dp(2), 0) }
        recentBtn.visibility = View.GONE
        bar.addView(recentBtn)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        layoutBtn = makeBtn("") { cyclePageLayout() }
        imgSwitchBtn = makeBtn("") { cyclePageLayout() }
        imgSwitchBtn.textSize = 12f
        imgSwitchBtn.visibility = View.GONE
        val centerBtn = makeBtn("Centrali-\nzar") { centerPage() }
        centerBtnRef = centerBtn
        settingsBtn = makeBtn("Configu-\nrar") { showSettings() }
        val rotBtn = makeBtn("\u21BB") { rotateScreen() }
        rotBtnRef = rotBtn
        rotBtn.textSize = 18f
        rotBtn.contentDescription = "Girar a tela 90° para a direita"
        rotBtn.layoutParams = LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(dp(2), 0, dp(2), 0) }
        pdfSwipeBtn = makeBtn("Barrar troca por deslizamento") { toggleLock() }
        pdfSwipeBtn.textSize = 12f
        pdfSwipeBtn.visibility = View.GONE
        (centerBtn.layoutParams as LinearLayout.LayoutParams).weight = 0.8f
        (settingsBtn.layoutParams as LinearLayout.LayoutParams).weight = 0.8f
        (pdfSwipeBtn.layoutParams as LinearLayout.LayoutParams).weight = 1.4f
        reopenCurBtn = makeBtn("Reabrir\narquivo atual") { reopenCurrent() }
        reopenCurBtn.textSize = 12f
        ocrBtn = makeBtn("OCR") { startOcr() }
        reopenLastBtn = makeBtn("Reabrir\núltimo arquivo") { reopenLast() }
        reopenLastBtn.textSize = 12f
        (reopenCurBtn.layoutParams as LinearLayout.LayoutParams).weight = 1.25f
        (imgSwitchBtn.layoutParams as LinearLayout.LayoutParams).weight = 1f
        (ocrBtn.layoutParams as LinearLayout.LayoutParams).weight = 0.6f
        (reopenLastBtn.layoutParams as LinearLayout.LayoutParams).weight = 1.25f
        for (b in listOf(reopenCurBtn, imgSwitchBtn, reopenLastBtn)) {
            b.textSize = 11f
            b.setPadding(dp(1), 0, dp(1), 0)
        }
        reopenCurBtn.visibility = View.GONE
        ocrBtn.visibility = View.GONE
        reopenLastBtn.visibility = View.GONE
        row2.addView(reopenCurBtn)
        row2.addView(imgSwitchBtn)
        row2.addView(ocrBtn)
        row2.addView(layoutBtn)
        row2.addView(centerBtn)
        row2.addView(pdfSwipeBtn)
        pageViewBtn = makeBtn("Ver página") { showImageViewer("pdfpage:${currentPage()}") }
        pageViewBtn.visibility = View.GONE
        row2.addView(pageViewBtn)
        row2.addView(rotBtn)
        editBtn = makeBtn("Editar") { showTxtEditor() }
        editBtn.visibility = View.GONE
        row2.addView(editBtn)
        row2.addView(settingsBtn)
        row2.addView(reopenLastBtn)
        val row2Lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        row2Lp.topMargin = dp(2)
        bar.addView(row2, row2Lp)
        rowTwo = row2

        status = TextView(this).apply {
            text = "Toque em Abrir e escolha um PDF, DOC, DOCX, ODT, TXT, EPUB, CBZ, CBR ou CB7."
            textSize = 13f
            setPadding(dp(10), dp(6), dp(10), dp(2))
        }
        // a linha de status não aparece mais no cabeçalho (o TextView existe só para o código interno)

        root.addView(
            bar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        // número da página, sempre visível (inclusive com a barra escondida)
        pageIndicator = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = (resources.displayMetrics.widthPixels * 0.9f).toInt()
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B3000000"))
                cornerRadius = dp(14).toFloat()
            }
            visibility = View.GONE
        }
        // indicador de carregamento do arquivo: centralizado e colado acima do número da página
        loadIndicator = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B3000000"))
                cornerRadius = dp(14).toFloat()
            }
            visibility = View.GONE
        }
        indBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        indBox.addView(loadIndicator, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        indBox.addView(pageIndicator, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val indLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        indLp.bottomMargin = dp(14)
        root.addView(indBox, indLp)
        pageIndicator.setOnClickListener { showGoToDialog() } // toque no número: ir para a página

        // barra da seleção de texto (modo Original)
        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE222222"))
                cornerRadius = dp(24).toFloat()
            }
            visibility = View.GONE
        }
        val copyBtn = makeBtn("Copiar") { copySelection() }
        val cancelBtn = makeBtn("Cancelar") { clearSelection() }
        for (b in listOf(copyBtn, cancelBtn)) {
            b.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(4), 0, dp(4), 0) }
            b.setPadding(dp(16), 0, dp(16), 0)
            selBar.addView(b)
        }
        root.addView(
            selBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(60) }
        )

        setContentView(root)
        // rolou (a lista ou a página ampliada): redesenha o pedaço visível em resolução total
        root.viewTreeObserver.addOnScrollChangedListener { scheduleTiles() }

        controller = WindowCompat.getInsetsController(window, root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.navigationBars())

        // a barra de botões respeita a barra de status e o recorte da câmera
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sb = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            bar.setPadding(dp(6) + sb.left, sb.top + dp(4), dp(6) + sb.right, dp(4))
            (indBox.layoutParams as FrameLayout.LayoutParams).bottomMargin = sb.bottom + dp(12)
            indBox.requestLayout()
            (selBar.layoutParams as FrameLayout.LayoutParams).bottomMargin = sb.bottom + dp(58)
            selBar.requestLayout()
            insets
        }

        // "Voltar" desfaz o salto de um link interno (volta para onde você estava)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (instrPanel != null) {
                    hideInstructions()
                } else if (txtHome && currentUri == null) {
                    txtHome = false
                    updateLabels()
                } else if (backStack.isNotEmpty()) {
                    val pos = backStack.removeAt(backStack.size - 1)
                    if (reflowMode && !pagesComplete) {
                        // durante o processamento do Refluxo, a mesma rolagem rápida do salto de ida
                        jumpToPage(pos.coerceIn(0, (list.adapter?.itemCount ?: 1) - 1))
                    } else {
                        lm().scrollToPositionWithOffset(pos, 0)
                    }
                } else {
                    // igual ao botão "Fechar": encerra a tela, sem guardar zoom nem rotação para a próxima
                    finish()
                }
            }
        })

        applyMode()
        applyTheme()
        updateLabels()
        ViewCompat.requestApplyInsets(root)

        val first = intent?.data
        if (first != null) {
            if (savedInstanceState == null && !intent.getBooleanExtra(EXTRA_NEW_WINDOW, false) &&
                windowsWithPdf > 0
            ) askForExternalPdf(first)
            else open(first)
        }
    }

    private var hasPdf = false

    /**
     * PDF aberto de fora do app (toque no arquivo) quando já há outro aberto: o Android o põe numa tela
     * nova sobre a anterior; aqui o usuário escolhe uma janela separada ou desiste.
     */
    private fun askForExternalPdf(uri: Uri) {
        val canNew = liveWindows - 1 < MAX_WINDOWS // esta tela será trocada pela nova janela
        val b = AlertDialog.Builder(this)
            .setTitle("Abrir este arquivo:")
            .setCancelable(false)
            .setMessage(
                if (canNew) "Em uma nova janela, o arquivo que você estava lendo continua aberto. " +
                    "Nesta janela, ele é fechado e substituído (as configurações dele ficam guardadas)."
                else "Já há $MAX_WINDOWS arquivos abertos. Nesta janela, o arquivo que você estava lendo é " +
                    "fechado e substituído (as configurações dele ficam guardadas)."
            )
            .setNegativeButton("Cancelar") { _, _ -> finish() }
            .setNeutralButton("Nesta janela") { _, _ ->
                // fecha o PDF que estava aberto antes (a janela usada por último) e abre este aqui
                val prev = lastResumed?.get()?.takeIf { it !== this && !it.isFinishing }
                if (prev != null) {
                    prev.savePage(true)
                    prev.saveCenter(true)
                    prev.finish()
                }
                open(uri)
            }
        if (canNew) {
            b.setPositiveButton("Nova janela") { _, _ ->
                openInNewWindow(uri)
                finish() // esta tela de passagem fecha; a nova janela fica separada
            }
        }
        b.show()
    }

    override fun onResume() {
        super.onResume()
        lastResumed = java.lang.ref.WeakReference(this)
        // para encerrar de vez quando o app for arrastado para fora dos "recentes"
        try { startService(Intent(this, CloseService::class.java)) } catch (_: Exception) {}
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // a rotação não pode mudar a página: guarda a atual e volta a ela depois do novo layout
        val pg = if (currentUri != null && (list.adapter?.itemCount ?: 0) > 0) currentPage() else -1
        applyWidth()
        list.adapter?.notifyDataSetChanged()
        if (pg >= 0) {
            val fix = Runnable {
                lm().scrollToPositionWithOffset(pg, 0)
                // modo Original com zoom: depois de girar, a página volta ao meio da tela
                if (!reflowMode && zoom > 1f) hScroll.scrollTo(((listWidth - hScroll.width) / 2).coerceAtLeast(0), 0)
            }
            list.post(fix)
            list.postDelayed(fix, 250)
        }
    }

    override fun onPause() {
        super.onPause()
        stopZoomRepeat()
        // gravação imediata (commit): se o app for fechado à força logo depois, não se perde
        savePage(true)
        saveCenter(true)
    }

    override fun onStop() {
        super.onStop()
        savePage(true)
        saveCenter(true)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (liveWindows > 0) liveWindows--
        if (hasPdf && windowsWithPdf > 0) windowsWithPdf--
        loadToken++
        closeRenderer()
        renderExec.shutdownNow()
        try { epubZip?.close() } catch (_: Throwable) {}
        try { epubFile?.delete() } catch (_: Throwable) {}
        try { File(cacheDir, "mobi_${System.identityHashCode(this)}.epub").delete() } catch (_: Throwable) {}
        try { File(cacheDir, "slides_${System.identityHashCode(this)}.zip").delete() } catch (_: Throwable) {}
        imgExec.shutdownNow()
        textExec.execute {
            synchronized(docLock) {
                try { sharedDoc?.close() } catch (_: Throwable) {}
                try { docFis?.close() } catch (_: Throwable) {}
                docFis = null
                docChannel = null
                try { docPfd?.close() } catch (_: Throwable) {}
                sharedDoc = null
            }
        }
        textExec.shutdown()
    }

    // ------------------------------------------------------------------ interface

    private fun lm(): LinearLayoutManager = list.layoutManager as LinearLayoutManager

    private fun makeBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                // com a tela ocupada, o 2º toque de um toque duplo pode chegar depois do menu aparecer: ignora
                if (SystemClock.uptimeMillis() - barShownAt < 500) return@setOnClickListener
                onClick()
            }
            buttons.add(this)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(dp(2), 0, dp(2), 0) }
        }

    /** Tela inicial: o botão Abrir ganha contorno preto (claro no modo Noite, para continuar visível). */
    private fun styleOpenBtn() {
        val fill = if (night) Color.parseColor("#2C2C2C") else Color.parseColor("#D8D3C4")
        if (currentUri == null && !txtHome) {
            openBtn.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                setStroke(dp(2), if (night) Color.parseColor("#BBBBBB") else Color.BLACK)
                cornerRadius = dp(4).toFloat()
            }
        } else {
            openBtn.setBackgroundColor(fill)
        }
        // faixa fina do alto: na tela inicial leva moldura e fica colada no botão grande
        if (currentUri == null && !txtHome) {
            topBtn.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                setStroke(dp(2), if (night) Color.parseColor("#BBBBBB") else Color.BLACK)
                cornerRadius = dp(4).toFloat()
            }
            (topBtn.layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
        } else {
            topBtn.setBackgroundColor(fill)
            (topBtn.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(3)
        }
        topBtn.requestLayout()
        // faixa de baixo ("Listar os últimos documentos abertos"): mesma moldura da faixa do alto
        recentBtn.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(2), if (night) Color.parseColor("#BBBBBB") else Color.BLACK)
            cornerRadius = dp(4).toFloat()
        }
    }

    private fun updateLabels() {
        modeBtn.text = if (docIsOdt) (if (odtApprox) "ODT Modo Refluxo" else "ODT Modo Aproximado")
        else if (docKind.isNotEmpty()) "$docKind: só Refluxo"
        else if (docIsEpub) "EPUB: só Refluxo"
        else if (docIsTxt) "TXT: só Refluxo"
        else if (docIsDoc) "DOC: só Refluxo"
        else if (docIsOdt) "ODT: só Refluxo"
        else if (docIsDocx) "DOCX: só Refluxo"
        else if (reflowMode) "PDF Modo Original" else "PDF Modo Refluxo"
        // sem documento aberto: só o botão Abrir, ocupando a linha toda; com documento: Abrir reduzido + demais botões
        val noDoc = currentUri == null
        val big = noDoc && !txtHome // tela inicial com o botão grande (no "TXT" inicial o Abrir é normal)
        val isPdf = !docIsComic && !docIsEpub && !docIsDocx && !docIsDoc
        modeBtn.visibility = if (!noDoc && (isPdf || docIsOdt)) View.VISIBLE else View.GONE // os demais tipos só têm Refluxo
        themeBtn.visibility = if (noDoc) View.GONE else View.VISIBLE
        for (b in sizeBtns) b.visibility = if (noDoc) View.GONE else View.VISIBLE
        searchBtnRef.visibility = if (noDoc || docIsComic) View.GONE else View.VISIBLE
        swipeBtn.visibility = if (docIsComic && !noDoc) View.VISIBLE else View.GONE
        pageViewBtn.visibility = if (!noDoc && isPdf && reflowMode && scanFigs) View.VISIBLE else View.GONE
        layoutBtn.visibility = if (docIsImage) View.GONE else View.VISIBLE // fotos: têm o botão próprio (Troca)
        imgSwitchBtn.visibility = if (docIsImage && !noDoc) View.VISIBLE else View.GONE
        // fotos: "Centralizar" fica na 2ª fileira entre "Troca" e "OCR"; nos demais tipos, depois de "Trocar pág"
        val photos = docIsImage && !noDoc
        (centerBtnRef.parent as? ViewGroup)?.removeView(centerBtnRef)
        rowTwo.addView(centerBtnRef, if (photos) rowTwo.indexOfChild(ocrBtn) else rowTwo.indexOfChild(layoutBtn) + 1)
        // nas fotos a 2ª fileira tem um botão a mais: letra, margens internas e "girar" um pouco menores
        centerBtnRef.textSize = if (photos) 11f else 13f
        centerBtnRef.setPadding(dp(if (photos) 1 else 4), 0, dp(if (photos) 1 else 4), 0)
        (centerBtnRef.layoutParams as LinearLayout.LayoutParams).weight = if (photos) 0.85f else 0.8f
        rotBtnRef.layoutParams.width = dp(if (photos) 40 else 44)
        rotBtnRef.requestLayout()
        settingsBtn.visibility = if (docIsImage) View.GONE else View.VISIBLE // fotos: sem configurações
        newBtn.visibility = if ((!noDoc && docIsTxt) || (noDoc && txtHome)) View.VISIBLE else View.GONE // "Novo" e "Editar": só TXT
        editBtn.visibility = if (!noDoc && docIsTxt) View.VISIBLE else View.GONE
        txtBtn.visibility = if (big) View.VISIBLE else View.GONE
        closeBtn.visibility = if (big) View.VISIBLE else View.GONE
        topBtn.text = if (noDoc) "Voltar para a tela anterior" else TOP_BTN_DOC
        topBtn.textSize = if (noDoc) 11f else 10f // com documento o texto é comprido: letra um pouco menor
        topBtn.maxLines = 1
        rowOne.gravity = if (big) Gravity.TOP else Gravity.CENTER_VERTICAL
        rowOne.isBaselineAligned = !big // tela inicial: nada desloca o botão grande, para as faixas ficarem coladas
        recentBtn.visibility = if (big && !recentOpen) View.VISIBLE else View.GONE
        reopenCurBtn.visibility = if (docIsImage) View.VISIBLE else View.GONE
        ocrBtn.visibility = if (docIsImage) View.VISIBLE else View.GONE
        reopenLastBtn.visibility = if (docIsImage) View.VISIBLE else View.GONE
        swipeBtn.text = if (swipeLock) "Soltar troca por deslizamento" else "Barrar troca por deslizamento"
        pdfSwipeBtn.visibility = if (!noDoc && isPdf && !reflowMode) View.VISIBLE else View.GONE
        pdfSwipeBtn.text = swipeBtn.text
        applySwipeLock()
        rowTwo.visibility = if (noDoc) View.GONE else View.VISIBLE
        centerBtnRef.visibility = if (reflowMode) View.GONE else View.VISIBLE // só PDF Original, CBZ e CBR
        if (big) {
            openBtn.text = openBtnStartText()
            openBtn.maxLines = 2
            openBtn.setLineSpacing(dp(18).toFloat(), 1f)
            openBtn.setPadding(dp(8), 0, dp(64), 0) // à direita ficam o "TXT" e o "Fechar"
            // o maior tamanho em que cada frase ainda cabe numa só linha
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(openBtn, 11, 26, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        } else {
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeWithDefaults(openBtn, androidx.core.widget.TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE)
            openBtn.text = "Abrir"
            openBtn.maxLines = 1
            openBtn.setLineSpacing(0f, 1f)
            openBtn.setPadding(dp(4), 0, dp(4), 0)
        }
        openBtn.minHeight = openBtnMinH
        openBtn.minimumHeight = openBtnMinH
        if (!big) openBtn.textSize = 13f
        // tela inicial: letra estreita (condensada), que permite caracteres mais altos na mesma largura
        if (big) openBtn.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        else openBtn.setTypeface(null, Typeface.NORMAL)
        (openBtn.layoutParams as LinearLayout.LayoutParams).apply {
            weight = 1f
            topMargin = 0
            // tela inicial: altura fixa (o dobro do que era) e a linha inteira um pouco mais abaixo
            height = if (big) dp(100) else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        rowOne.setPadding(0, 0, 0, 0) // tela inicial: botão grande colado na faixa fina
        // tela inicial: duas linhas à esquerda, centradas na altura; depois, "Abrir" centrado
        openBtn.gravity = if (big) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
        openBtn.includeFontPadding = false
        styleOpenBtn()
        openBtn.requestLayout()
        themeBtn.text = if (night) "☀ Dia" else "☾ Noite"
        layoutBtn.text = if (isBook) "Trocar pág: Vertical" else "Trocar pág: Horizontal" // mostra para onde o toque leva
        imgSwitchBtn.text = if (isBook) "Troca:\nVertical" else "Troca:\nHorizontal"
    }

    private fun launchPicker() {
        pickWithManager(
            arrayOf(
                "application/pdf", "application/epub+zip", "application/x-mobipocket-ebook", "application/vnd.amazon.ebook", "application/rtf", "text/rtf", "application/vnd.ms-powerpoint", "application/vnd.openxmlformats-officedocument.presentationml.presentation", "application/vnd.oasis.opendocument.presentation", "application/msword", "text/plain", "image/jpeg", "image/png", "image/gif", "image/webp", "image/avif", "image/svg+xml", "image/heic", "image/heif", "image/x-icon", "image/vnd.microsoft.icon",
                "application/vnd.comicbook+zip", "application/vnd.comicbook-rar", "application/x-cbz", "application/x-cbr", "application/x-cb7", "application/x-7z-compressed",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.oasis.opendocument.text",
                "application/octet-stream"
            )
        )
    }

    /** Abrir arquivo: oferece escolher o gerenciador (sistema ou File Manager Plus), como o "Abrir local". */
    private fun pickWithManager(types: Array<String>) {
        askManager("Abrir com", { Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*") }) { pkg ->
            mgrPkg = pkg
            try { picker.launch(types) } catch (_: Throwable) {
                mgrPkg = null
                try { picker.launch(types) } catch (_: Throwable) {}
            }
        }
    }

    private var instrPanel: ScrollView? = null
    private var openTaps = 0
    private var openRunnable: Runnable? = null

    /** Texto do botão da tela inicial: duas linhas, com a primeira expressão de cada uma colorida. */
    private fun openBtnStartText(): CharSequence {
        val lines = listOf(
            Triple("Toque aqui", " uma vez para abrir documentos.", Color.parseColor("#1B4DB3")),
            Triple("Toque duplo", " = abre instruções.", Color.parseColor("#1B7A34"))
        )
        val sb = android.text.SpannableStringBuilder()
        for ((i, l) in lines.withIndex()) {
            if (i > 0) sb.append('\n')
            val s = sb.length
            sb.append(l.first)
            sb.setSpan(ForegroundColorSpan(l.third), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(l.second)
        }
        sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    /** Um toque: gerenciador de arquivos (ou fecha a janela aberta); dois: instruções. No "Abrir" do menu de leitura, três: últimos documentos. */
    private fun onOpenClick() {
        if (instrPanel != null) {
            hideInstructions()
            return
        }
        if (txtHome && currentUri == null) { // tela inicial do TXT: abre direto o seletor de arquivos .txt
            pickWithManager(arrayOf("text/plain"))
            return
        }
        openTaps++
        openRunnable?.let { openBtn.removeCallbacks(it) }
        openRunnable = null
        if (currentUri == null && openTaps >= 2) { // tela inicial: não há toque triplo, as instruções abrem já
            openTaps = 0
            showInstructions()
            return
        }
        if (openTaps >= 3) {
            openTaps = 0
            showRecentDocs()
            return
        }
        val r = Runnable {
            val n = openTaps
            openTaps = 0
            openRunnable = null
            if (n == 1) launchPicker() else showInstructions()
        }
        openRunnable = r
        openBtn.postDelayed(r, android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
    }

    private fun hideInstructions() {
        instrPanel?.let { root.removeView(it) }
        instrPanel = null
        if (recentOpen) { // fechou a lista: a faixa "Listar os últimos documentos abertos" volta
            recentOpen = false
            if (currentUri == null && !txtHome) recentBtn.visibility = View.VISIBLE
        }
    }

    /** Janela logo abaixo do menu (instruções ou lista de documentos); o botão Abrir continua tocável. */
    private fun showPanel(content: View, top: Int = bar.bottom) {
        hideInstructions()
        if (!barVisible) toggleBar()
        val bg = if (night) Color.parseColor("#1E1E1E") else Color.parseColor("#FAF8F3")
        val maxH = (resources.displayMetrics.heightPixels * 0.7f).toInt()
        val sv = object : ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) {
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
            }
        }
        sv.setBackgroundColor(bg)
        sv.isClickable = true // consome os toques: não passam para a página
        sv.addView(content)
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
        )
        lp.topMargin = top
        root.addView(sv, lp)
        instrPanel = sv
    }

    private fun showInstructions() {
        val fg = if (night) Color.parseColor("#D6D3CB") else Color.parseColor("#1B1B1B")
        showPanel(TextView(this).apply {
            text = INSTRUCTIONS
            textSize = 14f
            setTextColor(fg)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        })
    }

    // ---- últimos documentos abertos ----
    private fun recentList(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val arr = org.json.JSONArray(getSharedPreferences("leitor", MODE_PRIVATE).getString("recentDocs", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Pair(o.getString("u"), o.getString("n")))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** O último aberto vai para o topo; passando de 20, o mais antigo sai. */
    private fun addRecent(uri: Uri, fullName: String) {
        try {
            val list = recentList().filter { it.first != uri.toString() }.toMutableList()
            list.add(0, Pair(uri.toString(), fullName))
            val arr = org.json.JSONArray()
            for (p in list.take(20)) arr.put(org.json.JSONObject().put("u", p.first).put("n", p.second))
            getSharedPreferences("leitor", MODE_PRIVATE).edit().putString("recentDocs", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    /** Tira um documento do histórico (não mexe no arquivo). */
    private fun removeRecent(uriStr: String) {
        try {
            val list = recentList().filter { it.first != uriStr }
            val arr = org.json.JSONArray()
            for (p in list) arr.put(org.json.JSONObject().put("u", p.first).put("n", p.second))
            getSharedPreferences("leitor", MODE_PRIVATE).edit().putString("recentDocs", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun showRecentDocs() {
        val fg = if (night) Color.parseColor("#D6D3CB") else Color.parseColor("#1B1B1B")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        box.addView(TextView(this).apply {
            text = "Para abrir arquivos e fechar esta janela: toque duas vezes no botão grande acima. Ou, toque em um dos itens da lista abaixo."
            textSize = 14f
            setTextColor(fg)
            setPadding(0, 0, 0, dp(10))
        })
        box.addView(TextView(this).apply {
            text = "Últimos 20 documentos abertos:"
            textSize = 12f
            alpha = 0.7f
            setTextColor(fg)
            setPadding(0, 0, 0, dp(6))
        })
        val items = recentList()
        if (items.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "Nenhum documento aberto ainda."
                textSize = 14f
                setTextColor(fg)
            })
        }
        val green = if (night) Color.parseColor("#5FD068") else Color.parseColor("#1B8A2E")
        for ((i, p) in items.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM // o "Remover" fica na última linha do nome
            }
            row.addView(TextView(this).apply {
                text = "${i + 1}. ${p.second}" // nome inteiro, com a extensão
                textSize = 14f
                setTextColor(fg)
                setPadding(0, dp(6), dp(8), dp(6))
                setOnClickListener {
                    hideInstructions()
                    chooseWhereToOpen(Uri.parse(p.first))
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = "Remover"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(green)
                setPadding(dp(12), dp(6), 0, dp(6))
                setOnClickListener {
                    // só tira o nome da lista; o arquivo continua onde está
                    removeRecent(p.first)
                    val keep = (instrPanel as? ScrollView)?.scrollY ?: 0
                    showRecentDocs()
                    (instrPanel as? ScrollView)?.post { (instrPanel as? ScrollView)?.scrollTo(0, keep) }
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(row)
        }
        if (currentUri == null && !txtHome) {
            // tela inicial: a janela toma o lugar da faixa, logo abaixo do botão grande
            showPanel(box, bar.top + rowOne.bottom)
            recentOpen = true
            recentBtn.visibility = View.GONE
        } else {
            showPanel(box)
        }
    }

    private fun toggleBar() {
        if (barVisible) hideInstructions()
        barVisible = !barVisible
        if (barVisible) barShownAt = SystemClock.uptimeMillis()
        bar.visibility = if (barVisible) View.VISIBLE else View.GONE
        // só a barra de status acompanha o menu; a de navegação fica sempre escondida, para que um
        // deslize que começa na borda inferior não seja tomado pelo Android como "voltar ao início"
        if (barVisible) controller.show(WindowInsetsCompat.Type.statusBars())
        else controller.hide(WindowInsetsCompat.Type.statusBars())
        controller.hide(WindowInsetsCompat.Type.navigationBars())
        updatePageIndicator() // o número da página aparece e some junto com o menu
    }

    /** Próximo nível padrão (grade de 1 em 1 sp = 1/16) no sentido pedido, a partir de um valor qualquer. */
    private fun snapLevel(cur: Float, dir: Int): Float {
        val eps = 0.001f
        return if (dir > 0) kotlin.math.floor(cur + eps) + 1f else kotlin.math.ceil(cur - eps) - 1f
    }

    private fun applyRotation() {
        // o Android costuma recusar o retrato de cabeça para baixo: no 180° o próprio app gira o conteúdo
        root.rotation = if (rotation == 2) 180f else 0f
        requestedOrientation = when (rotation) {
            1 -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            2 -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT // 180°: o conteúdo é girado pelo app
            3 -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun rotateScreen() {
        rotation = (rotation + 1) % 4
        applyRotation()
        saveDocSettings()
    }

    /** Um passo de zoom (1/16). [coarse]: toque duplo em foto, que dá um passo maior (25% acima de x1). */
    private fun changeSize(dir: Int, coarse: Boolean = false) {
        if (reflowMode) {
            textSp = snapLevel(textSp, dir).coerceIn(TEXT_MIN, TEXT_MAX)
            saveDocSettings()
            reflowAdapter.notifyDataSetChanged()
            updatePageIndicator()
        } else if (docIsImage && coarse) {
            // toque duplo em foto: abaixo de x1 os degraus de 1/16; acima, degraus de 25% (1; 1,25; 1,56; 1,95…)
            val eps = 0.001f
            val levels = ArrayList<Float>()
            var k = ZOOM_MIN * 16f
            while (k < 16f - eps) { levels.add(k * ZOOM_UNIT); k += 1f }
            var z = 1f
            while (z < zoomMax() - eps) { levels.add(z); z *= 1.25f }
            levels.add(zoomMax())
            val nz = if (dir > 0) levels.firstOrNull { it > zoom + eps } ?: zoomMax()
                     else levels.lastOrNull { it < zoom - eps } ?: ZOOM_MIN
            setZoom(nz, resources.displayMetrics.widthPixels / 2f)
        } else {
            val sp = snapLevel(zoom * 16f, dir)
            setZoom(sp * ZOOM_UNIT, resources.displayMetrics.widthPixels / 2f)
        }
    }

    private var zoomRepeat: Runnable? = null

    private fun stopZoomRepeat() {
        zoomRepeat?.let { main.removeCallbacks(it) }
        zoomRepeat = null
    }

    /** A− / A+: tocar e segurar faz o zoom correr sozinho até soltar (o toque curto continua valendo um passo). */
    @SuppressLint("ClickableViewAccessibility")
    private fun holdToRepeat(btn: Button, dir: Int) {
        btn.setOnLongClickListener {
            if (SystemClock.uptimeMillis() - barShownAt < 500) return@setOnLongClickListener true
            stopZoomRepeat()
            val r = object : Runnable {
                override fun run() {
                    if (!btn.isShown) {
                        stopZoomRepeat()
                        return
                    }
                    holdStep(dir)
                    main.postDelayed(this, if (reflowMode) 150L else 100L)
                }
            }
            zoomRepeat = r
            r.run()
            true
        }
        btn.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) stopZoomRepeat()
            false
        }
    }

    /**
     * Um passo do zoom automático: proporcional (4% do nível atual), para o crescimento parecer constante
     * em toda a faixa. Ao cruzar o x1, para exatamente nele por um passo.
     */
    private fun holdStep(dir: Int) {
        val factor = if (dir > 0) HOLD_FACTOR else 1f / HOLD_FACTOR
        if (reflowMode) {
            var t = (textSp * factor).coerceIn(TEXT_MIN, TEXT_MAX)
            if ((textSp - TEXT_DEFAULT) * (t - TEXT_DEFAULT) < 0f) t = TEXT_DEFAULT
            if (t == textSp) return
            textSp = t
            saveDocSettings()
            reflowAdapter.notifyDataSetChanged()
            updatePageIndicator()
            return
        }
        var z = zoom * factor
        if ((zoom - 1f) * (z - 1f) < 0f) z = 1f
        setZoom(z, resources.displayMetrics.widthPixels / 2f)
    }

    /** Desenho já pronto da página [position] em outro tamanho: fica na tela (esticado) até o novo chegar, sem piscar. */
    private fun oldBitmap(position: Int): Bitmap? =
        bmpCache.snapshot().entries.lastOrNull { it.key.startsWith("$position|") }?.value

    /** Botão "x1": volta ao zoom padrão (no Refluxo, ao tamanho padrão do texto). */
    private fun resetSize() {
        if (reflowMode) {
            if (textSp == TEXT_DEFAULT) return
            textSp = TEXT_DEFAULT
            saveDocSettings()
            reflowAdapter.notifyDataSetChanged()
            updatePageIndicator()
        } else {
            setZoom(1f, resources.displayMetrics.widthPixels / 2f)
        }
    }

    /**
     * Tamanho de uma página no deslizamento vertical (modo Original). Em pé, a largura da lista (tela x zoom).
     * Com a tela deitada, o mesmo tamanho do deslizamento horizontal (no x1 a página inteira cabe na tela):
     * assim a rotação não muda o nível de zoom de um formato para o outro.
     */
    private fun verticalPageSize(sz: IntArray): Pair<Int, Int> {
        val screenW = resources.displayMetrics.widthPixels
        val viewH = if (list.height > 0) list.height else resources.displayMetrics.heightPixels
        // zoom < 1: proporcional à maior página do arquivo (menos em quadrinhos)
        val rel = zoom < 1f && !docIsComic && refUsedW > 0 && refUsedH > 0
        if (screenW > viewH) {
            val fit = if (rel) minOf(screenW.toFloat() / refUsedW, viewH.toFloat() / refUsedH)
            else minOf(screenW.toFloat() / sz[0], viewH.toFloat() / sz[1])
            return Pair((sz[0] * fit * zoom).toInt().coerceAtLeast(1), (sz[1] * fit * zoom).toInt().coerceAtLeast(1))
        }
        val w = (if (zoom < 1f) (listWidth * zoom * (if (rel) sz[0].toFloat() / refUsedW else 1f)).toInt() else listWidth).coerceAtLeast(1)
        return Pair(w, (w.toLong() * sz[1] / sz[0]).toInt().coerceAtLeast(1))
    }

    /** Zoom do modo original: mantém a página em que você está e o ponto focal. */
    private fun setZoom(newZoom: Float, focusX: Float) {
        val old = zoom
        zoom = newZoom.coerceIn(ZOOM_MIN, zoomMax())
        if (zoom == old) return
        saveDocSettings()

        val ratio = zoom / old
        val first = if (isBook) currentPage() else lm().findFirstVisibleItemPosition().coerceAtLeast(0)
        val topOff = if (isBook) 0 else (lm().findViewByPosition(first)?.top ?: 0)
        val sx = hScroll.scrollX

        applyWidth()
        lockPaging()
        imageAdapter.notifyDataSetChanged()
        lm().scrollToPositionWithOffset(first, (topOff * ratio).toInt())
        hScroll.doOnNextLayout {
            hScroll.scrollTo(((sx + focusX) * ratio - focusX).toInt().coerceAtLeast(0), 0)
        }
        updatePageIndicator() // mostra o nível de zoom
    }

    private fun toggleTheme() {
        night = !night
        saveDocSettings()
        applyTheme()
        updateLabels()
    }

    private fun cyclePageLayout() {
        // guarda a página atual para continuar nela no novo formato
        if (pendingPage < 0 && (list.adapter?.itemCount ?: 0) > 0) pendingPage = currentPage()
        // com zoom: guarda também onde o topo da página está na tela, para ela não sair do lugar
        val keepPage = pendingPage
        val keepTop = if (!reflowMode && zoom > 1f) pageTopOnScreen(keepPage) else null
        pageLayout = 1 - pageLayout
        if (docIsImage) getSharedPreferences("leitor", MODE_PRIVATE).edit().putInt("imgLayout", pageLayout).apply() // fotos: vale para todas
        saveDocSettings()
        // no modo Original mantém a centralização (deslocamento horizontal) ajustada no zoom
        val keepX = if (!reflowMode) hScroll.scrollX else 0
        hScroll.scrollTo(0, 0)
        applyMode()
        applyTheme()
        updateLabels()
        restorePending()
        if (keepTop != null) restorePageTop(keepPage, keepTop)
        updatePageIndicator()
        if (keepX > 0) hScroll.doOnNextLayout { hScroll.scrollTo(keepX, 0) }
    }

    /** Modo Original: altura na tela em que está o topo da página [p] (negativa se já passou do topo). */
    private fun pageTopOnScreen(p: Int): Int? {
        if (p < 0) return null
        val v = lm().findViewByPosition(p) ?: return null
        if (!isBook) return v.top
        // horizontal: a página rola por dentro da própria tela
        val sv = v as? ScrollView ?: return null
        val img = (sv.getChildAt(0) as? ViewGroup)?.getChildAt(0) ?: return null
        return img.top - sv.scrollY
    }

    /** Depois de trocar o formato: põe o topo da página [p] na mesma altura [top] em que estava. */
    private fun restorePageTop(p: Int, top: Int) {
        if (p >= (list.adapter?.itemCount ?: 0)) return
        if (!isBook) {
            lm().scrollToPositionWithOffset(p, top - list.paddingTop)
            return
        }
        // horizontal: só dá para rolar a página depois que ela for montada na tela
        list.doOnNextLayout {
            val sv = lm().findViewByPosition(p) as? ScrollView ?: return@doOnNextLayout
            val img = (sv.getChildAt(0) as? ViewGroup)?.getChildAt(0) ?: return@doOnNextLayout
            sv.scrollTo(0, (img.top - top).coerceAtLeast(0))
        }
    }

    /** Chave de ajuste deste PDF (cada PDF tem os seus). */
    private fun dk(name: String) = "$currentKey#$name"

    /** Grava os ajustes do PDF aberto que estão marcados como "Lembrar". */
    private fun saveDocSettings() {
        if (currentUri == null || currentKey.isEmpty()) return
        val e = getSharedPreferences("leitor", MODE_PRIVATE).edit()
        if (keepZoom) {
            e.putFloat(dk("zoom"), zoom)
            e.putFloat(dk("textSp"), textSp)
        }
        if (keepMode) e.putBoolean(dk("reflow"), reflowMode)
        if (keepLayout) e.putInt(dk("layout"), pageLayout)
        if (keepNight) e.putBoolean(dk("night"), night)
        if (keepRot) e.putInt(dk("rot"), rotation)
        e.apply()
    }

    /** Grava a centralização (posição horizontal do modo Original) junto com o zoom lembrado. */
    private fun saveCenter(sync: Boolean = false) {
        if (!keepZoom || currentUri == null || currentKey.isEmpty()) return
        val x = if (reflowMode) origScrollX else hScroll.scrollX
        val e = getSharedPreferences("leitor", MODE_PRIVATE).edit().putInt(dk("scrollX"), x)
        if (sync) e.commit() else e.apply()
    }

    /** Ao fim de um deslize rápido, completa o rolamento até o começo da página mais próxima. */
    /** Quanto o dedo precisa arrastar para trocar de página: 30% da largura (horizontal) ou 15% da altura (vertical). */
    private fun swipeNeeded(): Float = if (isBook) list.width * 0.30f else list.height * 0.15f

    /** Volta para a página em que o gesto começou (o arrasto foi curto demais para trocar). */
    private fun returnToOrigin() {
        val v = if (originPos >= 0) lm().findViewByPosition(originPos) else null
        if (v == null) {
            snapToNearestPage()
            return
        }
        val dx = v.left
        if (dx != 0) list.smoothScrollBy(dx, 0)
    }

    private fun snapToNearestPage() {
        if (list.layoutManager == null || (list.adapter?.itemCount ?: 0) == 0) return
        if (isBook && !reflowMode && zoom > 1f) return
        val first = lm().findFirstVisibleItemPosition()
        if (first < 0) return
        val v = lm().findViewByPosition(first) ?: return
        // a página final para na mesma posição em que a página inicial estava ao começar o deslize
        // (no horizontal as páginas ocupam a tela toda: a posição que vale é sempre a página encaixada,
        // senão uma parada anterior "entre duas páginas" seria repetida nas seguintes)
        val off = 0 // a página que entra fica com o topo (ou a borda esquerda) alinhado à tela, como no toque lateral
        if (isBook) {
            val d1 = v.left - off
            val d2 = v.right - off
            val dx = if (abs(d1) <= abs(d2)) d1 else d2
            if (dx != 0) list.smoothScrollBy(dx, 0)
        } else {
            // a página que entra fica com o topo em y = 0 (sem a margem da lista), com ou sem zoom, e a rolagem lateral
            // no começo; foto: o centro dela no centro da tela
            val zoomed = !reflowMode && zoom > 1f
            // tela deitada: a página pode ser mais estreita que a tela, e então fica no meio
            if (zoomed) hScroll.smoothScrollTo(
                if (docIsImage || v.width <= hScroll.width) ((listWidth - hScroll.width) / 2).coerceAtLeast(0)
                else v.left.coerceAtLeast(0), 0
            )
            val o = v.top - entryTop(v)
            val nv = lm().findViewByPosition(first + 1)
            val d1 = o - off
            // topo da próxima página (com o espaço entre as páginas, que a altura sozinha não inclui)
            val d2 = if (nv != null) nv.top - entryTop(nv) - off else o + v.height - off
            val dy = if (abs(d1) <= abs(d2)) d1 else d2
            if (dy != 0) list.smoothScrollBy(0, dy)
        }
    }

    /**
     * Botão "Centralizar" (modo Original, qualquer zoom e formato).
     * Zoom x1: encaixa a página (vertical: alinha ao topo; horizontal: alinha à tela).
     * Zoom maior: centraliza a página no meio da tela, na horizontal e na vertical.
     */
    private fun centerPage() {
        if (currentUri == null) return
        if (list.layoutManager == null || (list.adapter?.itemCount ?: 0) == 0) return
        hScroll.fling(0)
        // no Refluxo não há zoom lateral: só alinha a página à tela
        val z = if (reflowMode) 1f else zoom
        // sentido horizontal: com zoom, o meio da página; sem zoom não há deslocamento lateral
        val cx = if (z > 1f) ((listWidth - hScroll.width) / 2).coerceAtLeast(0) else 0
        hScroll.smoothScrollTo(cx, 0)
        if (isBook) {
            if (z > 1f) {
                // sentido vertical: cada página tem a sua rolagem vertical; leva ao meio dela
                val sv = lm().findViewByPosition(currentPage()) as? ScrollView
                val child = sv?.getChildAt(0)
                if (sv != null && child != null) {
                    sv.smoothScrollTo(0, ((child.height - sv.height) / 2).coerceAtLeast(0))
                }
            } else {
                // zoom x1: alinha a página mais próxima à tela, como no fim de um deslize rápido
                val f = lm().findViewByPosition(lm().findFirstVisibleItemPosition()) ?: return
                val dx = if (-f.left > f.width / 2) f.right else f.left
                if (dx != 0) list.smoothScrollBy(dx, 0)
            }
        } else {
            // a página que está no meio da tela
            val v = list.findChildViewUnder(list.width / 2f, list.height / 2f) ?: return
            val top = list.paddingTop
            val viewportH = list.height - top - list.paddingBottom
            val dy = if (z > 1f && v.height > viewportH) {
                (v.top + v.height / 2) - (top + viewportH / 2) // centro da página no centro da tela
            } else {
                v.top - entryTop(v) // alinha ao topo da tela (foto: ao centro)
            }
            if (dy != 0) list.smoothScrollBy(0, dy)
        }
    }

    private fun showSettings() {
        if (currentUri == null) {
            Toast.makeText(this, "Abra um arquivo para configurar.", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences("leitor", MODE_PRIVATE)
        fun row(label: String, value: Boolean, onChange: (Boolean) -> Unit): SwitchCompat =
            SwitchCompat(this).apply {
                textSize = 16f
                setPadding(0, dp(10), 0, dp(10))
                isChecked = value
                text = "$label: ${if (value) "Sim" else "Não"}"
                setOnCheckedChangeListener { _, c ->
                    text = "$label: ${if (c) "Sim" else "Não"}"
                    onChange(c)
                }
            }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        if (!docIsComic && !docIsEpub && !docIsDocx && !docIsDoc && !docIsOdt) box.addView(row("Detectar figuras de PDF escaneado no Refluxo", scanFigs) { c ->
            scanFigs = c
            prefs.edit().putBoolean(dk("scanFigs"), c).apply()
            updateLabels() // mostra/esconde o botão "Ver página"
            // o texto/figuras já extraídos eram de outro modo de detecção: extrai de novo
            pagesUri = null
            pagesComplete = false
            if (reflowMode) {
                if (pendingPage < 0 && (list.adapter?.itemCount ?: 0) > 0) pendingPage = currentPage()
                show()
            }
        })
        box.addView(row("Lembrar página", rememberPage) { c ->
            rememberPage = c
            prefs.edit().putBoolean(dk("remP"), c).apply()
            if (c) savePage()
        })
        box.addView(row("Lembrar zoom", keepZoom) { c ->
            keepZoom = c
            prefs.edit().putBoolean(dk("remZ"), c).apply()
            if (c) {
                saveDocSettings()
                saveCenter() // o zoom lembrado leva junto a centralização atual
            }
        })
        if (!docIsComic && !docIsEpub && !docIsDocx && !docIsDoc && !docIsOdt) box.addView(row("Lembrar modo PDF", keepMode) { c ->
            keepMode = c
            prefs.edit().putBoolean(dk("remM"), c).apply()
            if (c) saveDocSettings()
        })
        box.addView(row("Lembrar deslizamento", keepLayout) { c ->
            keepLayout = c
            prefs.edit().putBoolean(dk("remL"), c).apply()
            if (c) saveDocSettings()
        })
        box.addView(row("Lembrar Dia/Noite", keepNight) { c ->
            keepNight = c
            prefs.edit().putBoolean(dk("remN"), c).apply()
            if (c) saveDocSettings()
        })
        box.addView(row("Lembrar rotação", keepRot) { c ->
            keepRot = c
            prefs.edit().putBoolean(dk("remR"), c).apply()
            if (c) saveDocSettings()
        })
        box.addView(TextView(this).apply {
            text = "O padrão é \"Não\" para todos os itens.\n\n" +
                "O aplicativo inicia sempre no padrão, devendo ser configurado para cada novo arquivo aberto.\n\n" +
                "Ao abrir novamente um arquivo, ele volta como foi configurado."
            textSize = 12f
            alpha = 0.7f
            setPadding(0, dp(8), 0, dp(4))
        })
        val savedMgr = prefs.getString("localMgr", "") ?: ""
        if (savedMgr.isNotEmpty()) {
            val mgrName = mgrLabel(savedMgr)
            box.addView(TextView(this).apply {
                text = "Gerenciador de arquivos: usa sempre $mgrName. Toque aqui para voltar a escolher."
                textSize = 13f
                setTextColor(Color.parseColor("#1B4DB3"))
                setPadding(0, dp(6), 0, dp(6))
                setOnClickListener {
                    prefs.edit().remove("localMgr").apply()
                    text = "Pronto: o aplicativo voltará a perguntar qual gerenciador usar."
                    setOnClickListener(null)
                }
            })
        }
        val ref = arrayOfNulls<AlertDialog>(1)
        val bClose = dlgBtn("Fechar", ref) {}
        val bShare = dlgBtn("Compartilhar", ref) { shareCurrent() }
        val bOpen = dlgBtn("Abrir local", ref) { openFileLocation(null) }
        // só TXT: "Deletar arquivo" à esquerda, na linha do "Abrir local" (igual à janela das fotos)
        val bDel: View? = if (docIsTxt) dlgBtn("Deletar arquivo", ref) { confirmDeleteTxt() } else null
        val maxScrollH = (resources.displayMetrics.heightPixels - dp(210)).coerceAtLeast(dp(120))
        // rolável: na tela girada o conteúdo não cabe; os botões ficam fixos embaixo
        val sv = object : ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) {
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxScrollH, View.MeasureSpec.AT_MOST))
            }
        }
        sv.addView(box)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
            // linha 1: Abrir local (direita); linha 2: Compartilhar (esquerda) e Fechar (direita)
            addView(btnRow(bDel, bOpen), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(btnRow(bShare, bClose), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Neste arquivo:")
            .setView(content)
            .create()
        ref[0] = dlg
        dlg.show()
        balanceBottomMargin(dlg, bar, bClose)
    }

    private fun toggleMode() {
        if (docIsOdt && odtUri != null) {
            toggleOdt()
            return
        }
        if (docIsDocx || docIsEpub) {
            Toast.makeText(
                this, "${if (docIsComic) "Quadrinhos" else if (docIsTxt) "TXT" else if (docIsDoc) "DOC" else if (docIsOdt) "ODT" else if (docIsDocx) "DOCX" else if (docKind.isNotEmpty()) docKind else "EPUB"} só tem o modo Refluxo.", Toast.LENGTH_SHORT
            ).show()
            return
        }
        // guarda a página atual para continuar nela no outro modo
        if (pendingPage < 0 && (list.adapter?.itemCount ?: 0) > 0) pendingPage = currentPage()
        if (!reflowMode) origScrollX = hScroll.scrollX // saindo do Original: guarda a centralização
        reflowMode = !reflowMode
        saveDocSettings()
        hScroll.scrollTo(0, 0)
        applyMode()
        applyTheme()
        updateLabels()
        show()
        if (!reflowMode && origScrollX > 0) {
            // voltando ao Original: devolve a centralização que estava ao sair
            val x = origScrollX
            hScroll.doOnNextLayout { hScroll.scrollTo(x, 0) }
        }
    }

    /** ODT: alterna entre o modo Aproximado (PDF gerado) e o Refluxo, mantendo a posição relativa no documento. */
    private fun toggleOdt() {
        val base = odtUri ?: return
        val n = list.adapter?.itemCount ?: 0
        savePage()
        pendingFrac = if (n > 0) currentPage().toFloat() / n else -1f
        pendingPage = -1
        if (odtApprox) { // vai para o Refluxo
            odtApprox = false
            docIsDocx = true
            reflowMode = true
            currentUri = base
        } else { // vai para o Aproximado (o PDF é montado em show)
            odtApprox = true
            reflowMode = false
            currentUri = base
        }
        hScroll.scrollTo(0, 0)
        applyMode()
        applyTheme()
        updateLabels()
        show()
    }

    private fun applyPendingFrac(count: Int) {
        if (pendingFrac >= 0f && count > 0) {
            pendingPage = (pendingFrac * count).toInt().coerceIn(0, count - 1)
        }
        pendingFrac = -1f
    }

    /** Monta (ou reaproveita do cache) o PDF aproximado do ODT e o abre no visualizador do modo Original. */
    private fun showOdtApprox(uri: Uri, token: Int) {
        sizes.clear()
        imageAdapter.notifyDataSetChanged()
        infoRequested.clear()
        status.text = "Montando as páginas…"
        val key = currentKey
        Thread {
            try {
                setLoad(token, 0)
                val sha = java.security.MessageDigest.getInstance("SHA-1")
                    .digest(("odt-aprox-v1|$key").toByteArray()).joinToString("") { "%02x".format(it) }
                val dir = File(cacheDir, "odtpdf")
                dir.mkdirs()
                val out = File(dir, "$sha.pdf")
                if (!(out.exists() && out.length() > 0)) {
                    val src = File(cacheDir, "odt_src_${System.identityHashCode(this@MainActivity)}.odt")
                    copyUri(uri, src, token, 0, 20)
                    val tmp = File(dir, "$sha.tmp")
                    OdtPdf.build(src, tmp) { p -> setLoad(token, 20 + p * 75 / 100) }
                    try { out.delete() } catch (_: Throwable) {}
                    if (!tmp.renameTo(out)) throw IllegalStateException("Não foi possível guardar as páginas")
                    try { src.delete() } catch (_: Throwable) {}
                }
                val cfd = ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY)
                val count = try {
                    val pr = PdfRenderer(cfd)
                    try { pr.pageCount } finally { pr.close() }
                } finally {
                    try { cfd.close() } catch (_: Throwable) {}
                }
                main.post {
                    if (token != loadToken) return@post
                    // a partir daqui o documento é tratado como PDF (modo Original)
                    docIsDocx = false
                    reflowMode = false
                    currentUri = Uri.fromFile(out)
                    applyPendingFrac(count)
                    applyMode()
                    applyTheme()
                    updateLabels()
                    showOriginal(currentUri!!, token)
                }
            } catch (e: Throwable) {
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                    status.text = "Não foi possível montar as páginas."
                    Toast.makeText(this@MainActivity, "Não foi possível montar o modo Aproximado: ${e.message ?: "erro"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Monta a lista conforme o modo (refluxo/original) e o formato (vertical/horizontal). */
    private var comicFlingRun: Runnable? = null

    private fun cancelComicFling() {
        comicFlingRun?.let { list.removeCallbacks(it) }
        comicFlingRun = null
    }

    /**
     * Inércia vertical dos quadrinhos com zoom: usa o mesmo OverScroller do deslize lateral do Android,
     * com a mesma velocidade, então o deslize vertical corre igual ao horizontal.
     */
    private fun comicFling(vy: Int, limit: Int = Int.MAX_VALUE) {
        cancelComicFling()
        // o Android deixa a lista "arrastando" quando o deslize é tratado aqui; sem isso o estado
        // nunca voltava a parado e o novo arrasto não recalculava a página âncora da trava
        list.stopScroll()
        val sc = android.widget.OverScroller(this)
        sc.fling(0, 0, 0, vy, 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
        var last = 0
        val run = object : Runnable {
            override fun run() {
                if (!sc.computeScrollOffset()) {
                    comicFlingRun = null
                    comicFlingEnded(limit)
                    return
                }
                var y = sc.currY
                val capped = abs(y) >= limit
                if (capped) y = if (y < 0) -limit else limit
                val d = y - last
                last = y
                if (d != 0) {
                    val before = list.computeVerticalScrollOffset()
                    list.scrollBy(0, d)
                    if (list.computeVerticalScrollOffset() == before) {
                        comicFlingRun = null
                        comicFlingEnded(limit)
                        return
                    }
                }
                if (capped) {
                    comicFlingRun = null
                    return
                }
                list.postOnAnimation(this)
            }
        }
        comicFlingRun = run
        list.postOnAnimation(run)
    }

    /** Fim da corrida dos quadrinhos com zoom (sem a trava): se passou de página, encaixa o topo da página na tela. */
    private fun comicFlingEnded(limit: Int) {
        if (limit != Int.MAX_VALUE || isBook) return
        if (originPos >= 0 && lm().findFirstVisibleItemPosition() != originPos) snapToNearestPage()
    }

    private fun applySwipeLock() {
        (list.layoutManager as? PagerLayoutManager)?.swipeLock = lockOn()
    }

    private fun applyMode() {
        applyWidth()
        val orientation = if (isBook) LinearLayoutManager.HORIZONTAL else LinearLayoutManager.VERTICAL
        list.layoutManager = PagerLayoutManager(this, orientation)
        applySwipeLock()
        (hScroll as? FixedWidthScroll)?.verticalBias = true
        // desliga o snap antes de refazer: se ele já estava ligado a esta lista, um simples
        // "anexar de novo" não reinstala o ouvinte de fling e o deslize passaria a correr solto
        snapHelper.attachToRecyclerView(null)
        list.onFlingListener = null
        // o deslize corre solto, mais longe que o padrão do Android, e passa por várias páginas:
        // vertical em qualquer zoom; horizontal só no Refluxo ou no Original com zoom x1
        // (horizontal com zoom: sem inércia; a troca é pelo toque nas bordas ou arrastando além do canto)
        list.onFlingListener = object : RecyclerView.OnFlingListener() {
            override fun onFling(velocityX: Int, velocityY: Int): Boolean {
                if (scaling || pinchedRecently || selDragging) return true
                // Original/quadrinhos verticais COM zoom: nos 12/13 superiores o deslize rápido troca só uma página
                if (!isBook && !reflowMode && zoom > 1f && dragTopZone && !lockOn() && !selGesture) {
                    flingSeen = true
                    list.stopScroll()
                    val dirZ = if (velocityY > 0) 1 else -1
                    val nZ = list.adapter?.itemCount ?: 0
                    val fz = lm().findFirstVisibleItemPosition().coerceAtLeast(0)
                    val fvz = lm().findViewByPosition(fz)
                    val curZ = (if (fvz != null && fvz.bottom < list.height * 0.25f) fz + 1 else fz).coerceIn(0, (nZ - 1).coerceAtLeast(0))
                    // primeiro leva a página ao limite; só o deslize seguinte troca de página (entrando pelo topo)
                    val roomZ = roomToLimit(dirZ, curZ)
                    if (roomZ != 0 && !strongSwipe(velocityY.toFloat(), vertical = true)) gentleScroll(velocityY.toFloat(), roomZ)
                    else if (!scrollToPageLimit(dirZ, curZ, true)) comicStepVertical(dirZ, nZ, 0f)
                    return true
                }
                if (lockOn()) {
                    // trava ligada: o deslize rápido leva a página até a borda, sem passar para outra
                    if (!isBook) {
                        val dy = (list.layoutManager as? PagerLayoutManager)?.edgeDelta(velocityY > 0) ?: 0
                        if (dy != 0) comicFling(velocityY, abs(dy)) // mesma inércia nativa, parando na borda
                    }
                    return true
                }
                // quadrinhos com zoom, formato vertical: inércia nativa, igual à do deslize lateral
                if (docIsComic && !isBook && zoom > 1f && !inRightStrip) {
                    comicFling(velocityY)
                    return true
                }
                flingSeen = true
                if (oneTurnRule()) {
                    // 12/13 superiores: o deslize rápido troca só uma página
                    val v1 = if (isBook) velocityX else velocityY
                    swipeTurn(if (v1 > 0) 1 else -1, v1.toFloat()) // velocidade positiva = rumo à página seguinte
                    return true
                }
                // movimento curto não troca de página: o deslize rápido só vale se o dedo andou o bastante
                // troca horizontal, faixa inferior: basta um movimento pequeno (tão sensível quanto a faixa lateral)
                val minDrag = if (isBook && inBottomZone) dp(16).toFloat() else swipeNeeded()
                if (!(isBook && !reflowMode && zoom > 1f) && abs(dragAcc) < minDrag) {
                    list.stopScroll()
                    if (isBook) returnToOrigin()
                    return true
                }
                val v = if (isBook) velocityX else velocityY
                if (isBook && !reflowMode && zoom > 1f) return true
                val dist = (v * VERTICAL_FLING_SECONDS).toInt()
                if (dist == 0) return true
                val ms = (600f + abs(v) * 0.15f).coerceAtMost(2500f).toInt()
                val interp = android.view.animation.DecelerateInterpolator(2f)
                snapAfterFling = true
                if (isBook) list.smoothScrollBy(dist, 0, interp, ms)
                else list.smoothScrollBy(0, dist, interp, ms)
                return true
            }
        }
        applyListPadding()
        list.adapter = if (reflowMode) reflowAdapter else imageAdapter
        lockPaging()
    }

    /** Margem de 30 dp acima/abaixo no formato vertical; sem margem no horizontal e nas fotos (só a imagem atual aparece). */
    private fun applyListPadding() {
        val p = if (isBook || docIsImage) 0 else dp(30)
        if (list.paddingTop != p || list.paddingBottom != p) list.setPadding(0, p, 0, p)
    }

    /** Com zoom no modo original (formato horizontal), o dedo move a página ampliada em vez de virar. */
    private fun lockPaging() {
        (list.layoutManager as? PagerLayoutManager)?.userScrollEnabled =
            !(isBook && !reflowMode && zoom > 1f)
    }

    /** No modo original, a largura da lista vira largura da tela x zoom (rolagem lateral). */
    private fun applyWidth() {
        listWidth = (resources.displayMetrics.widthPixels * (if (reflowMode) 1f else maxOf(zoom, 1f))).toInt()
        list.layoutParams = FrameLayout.LayoutParams(listWidth, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun applyTheme() {
        val bg = if (night) Color.parseColor("#121212") else Color.parseColor("#FAF8F3")
        val gap = if (night) Color.parseColor("#0A0A0A") else Color.parseColor("#C9C5B9")
        val fg = if (night) Color.parseColor("#D6D3CB") else Color.parseColor("#1B1B1B")
        // nos dois modos o fundo da barra é opaco e contrastante: as frestas entre os botões formam linhas nítidas
        val barBg = if (night) Color.parseColor("#000000") else Color.parseColor("#FFFFFF")
        root.setBackgroundColor(bg)
        hScroll.setBackgroundColor(if (reflowMode) bg else gap)
        list.setBackgroundColor(if (reflowMode) bg else gap)
        bar.setBackgroundColor(barBg)
        status.setTextColor(fg)
        buttons.forEach {
            it.setTextColor(fg)
            it.setBackgroundColor(if (night) Color.parseColor("#2C2C2C") else Color.parseColor("#D8D3C4"))
        }
        editBtn.setTextColor(if (night) Color.parseColor("#FF6B6B") else Color.parseColor("#D32F2F"))
        editBtn.setTypeface(null, Typeface.BOLD)
        txtBtn.setTextColor(if (night) Color.parseColor("#F2F2F2") else Color.BLACK)
        closeBtn.setTextColor(if (night) Color.parseColor("#FF6B6B") else Color.parseColor("#D32F2F"))
        closeBtn.setTypeface(null, Typeface.BOLD)
        for (b in listOf(txtBtn, closeBtn)) b.background = GradientDrawable().apply {
            setColor(if (night) Color.parseColor("#2C2C2C") else Color.parseColor("#D8D3C4"))
            setStroke(dp(2), if (night) Color.parseColor("#BBBBBB") else Color.BLACK)
            cornerRadius = dp(4).toFloat()
        }
        txtBtn.setTypeface(null, Typeface.BOLD)
        styleOpenBtn()
        if (lockOn()) { // trava acionada: botão em destaque
            for (b in listOf(swipeBtn, pdfSwipeBtn)) {
                b.setBackgroundColor(Color.parseColor("#B5541C"))
                b.setTextColor(Color.WHITE)
            }
        }
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
        reflowAdapter.notifyDataSetChanged()
        imageAdapter.notifyDataSetChanged()
    }

    // ------------------------------------------------------------------ páginas

    /** Página que está na tela. */
    private fun currentPage(): Int {
        if (isBook) {
            val sv = snapHelper.findSnapView(lm())
            val sp = if (sv != null) list.getChildAdapterPosition(sv) else RecyclerView.NO_POSITION
            return if (sp != RecyclerView.NO_POSITION) sp else lm().findFirstVisibleItemPosition().coerceAtLeast(0)
        }
        val v = list.findChildViewUnder(list.width / 2f, list.height * (if (docIsImage) 0.5f else 0.3f))
        val p = if (v != null) list.getChildAdapterPosition(v) else RecyclerView.NO_POSITION
        return if (p != RecyclerView.NO_POSITION) p else lm().findFirstVisibleItemPosition().coerceAtLeast(0)
    }

    @Volatile private var reflowFocus = 0 // página em que o usuário está (prioridade do processamento)
    @Volatile private var focusLock = -1 // durante um salto: processa em volta da página de destino

    /** Mostra/esconde o indicador de carregamento: só com o menu visível e enquanto não chegou a 100%. */
    private fun refreshLoadIndicator() {
        val pct = loadPct
        if (pct in 0..99 && barVisible) {
            loadIndicator.text = if (reflowMode && !docIsEpub && !docIsDocx && !docIsComic) "Carregando Refluxo $pct%" else "Carregando… $pct%"
            loadIndicator.visibility = View.VISIBLE
        } else {
            loadIndicator.visibility = View.GONE
        }
    }

    /** Atualiza o progresso do carregamento (pode ser chamado de qualquer thread). */
    private fun setLoad(token: Int, pct: Int) {
        main.post {
            if (token != loadToken) return@post
            val v = pct.coerceAtMost(100)
            if (v == loadPct || (v < loadPct && v >= 0)) return@post // o indicador nunca volta atrás
            loadPct = v
            refreshLoadIndicator()
        }
    }

    /** Copia o arquivo escolhido para [dest], informando o progresso entre [lo] e [hi] por cento. */
    private fun copyUri(uri: Uri, dest: File, token: Int, lo: Int, hi: Int) {
        val total = try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        } catch (_: Throwable) { -1L }
        val ins = contentResolver.openInputStream(uri) ?: throw IllegalStateException("Não foi possível ler o arquivo")
        ins.use { input ->
            dest.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                var done = 0L
                var last = -1
                while (true) {
                    if (token != loadToken) throw java.util.concurrent.CancellationException()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = lo + ((hi - lo) * done / total).toInt()
                        if (pct != last) { last = pct; setLoad(token, pct) }
                    }
                }
            }
        }
        setLoad(token, hi)
    }

    private fun updatePageIndicator() {
        refreshLoadIndicator()
        if (docIsImage) {
            val f = comicFiles.getOrNull(currentPage())
            if (f != null && f.path != lastImgSaved) {
                lastImgSaved = f.path
                getSharedPreferences("leitor", MODE_PRIVATE).edit().putString("lastImgPath", f.path).apply()
            }
        }
        schedulePageSave()
        if (reflowMode && !pagesComplete && focusLock < 0 && (list.adapter?.itemCount ?: 0) > 0) reflowFocus = pageToSave()
        val n = list.adapter?.itemCount ?: 0
        if (n == 0 || !barVisible) {
            pageIndicator.visibility = View.GONE
            return
        }
        val p = (currentPage() + 1).coerceIn(1, n)
        // o nível de zoom aparece antes: "x2 Página 7 de 212". No Refluxo o nível é o tamanho do texto
        // em relação ao padrão (A+ / A− / pinça); no tamanho padrão (x1) não aparece
        val level = if (reflowMode) textSp / TEXT_DEFAULT else zoom
        val zoomTxt = if (kotlin.math.abs(level - 1f) > 0.005f) {
            "x" + String.format(java.util.Locale.US, "%.2f", level).trimEnd('0').trimEnd('.') + " "
        } else ""
        val line1 = "${zoomTxt}${if (docIsImage) "Arquivo" else "Página"} $p de $n"
        val extTxt = when {
            docIsImage -> (comicFiles.getOrNull(currentPage())?.extension?.lowercase()?.ifEmpty { null } ?: currentExt.ifEmpty { "jpg" })
            docIsComic -> currentExt.ifEmpty { slideKind.lowercase().ifEmpty { "cbz" } }
            docKind.isNotEmpty() -> docKind.lowercase()
            docIsEpub -> "epub"
            docIsTxt -> "txt"
            docIsDoc -> "doc"
            docIsOdt -> "odt"
            docIsDocx -> "docx"
            else -> currentExt.ifEmpty { "pdf" }
        }
        val dispName = if (docIsImage) (comicFiles.getOrNull(currentPage())?.nameWithoutExtension ?: currentName) else currentName
        val shownName = if (dispName.isBlank()) "" else {
            val maxLen = 30
            val tail = ".$extTxt"
            if (dispName.length + tail.length <= maxLen) dispName + tail
            else dispName.take((maxLen - tail.length - 1).coerceAtLeast(4)).trimEnd() + "…" + tail
        }
        if (shownName.isEmpty()) {
            pageIndicator.text = line1
        } else {
            // nome do arquivo em letras menores, abaixo do número da página
            val ss = SpannableString("$line1\n$shownName")
            ss.setSpan(
                android.text.style.RelativeSizeSpan(0.8f), line1.length + 1, ss.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            pageIndicator.text = ss
        }
        pageIndicator.visibility = View.VISIBLE
    }

    private fun restorePending() {
        val p = pendingPage
        if (p < 0) return
        val count = list.adapter?.itemCount ?: 0
        if (count > p) {
            pendingPage = -1
            // formato vertical: o começo da página no mesmo ponto das trocas de página
            lm().scrollToPositionWithOffset(p, if (isBook) 0 else entryOffset(p))
            val off = pendingOff
            pendingOff = 0f
            if (off > 0.001f && !docIsImage) applyRememberedOffset(p, off)
        }
    }

    /**
     * Página de destino no formato vertical, contando a partir da PRIMEIRA página visível no topo
     * (e não da que está no meio da tela, que com páginas curtas era outra e fazia pular ou não voltar).
     * Para trás, se o começo dela já passou do topo, o primeiro passo volta ao começo dela.
     */
    private fun verticalTarget(delta: Int, count: Int): Int {
        val first = lm().findFirstVisibleItemPosition().coerceAtLeast(0)
        val v = lm().findViewByPosition(first)
        val partial = v != null && v.top < entryTop(v) - dp(8)
        val t = when {
            delta > 0 -> first + delta
            partial -> first + delta + 1
            else -> first + delta
        }
        return t.coerceIn(0, count - 1)
    }

    /**
     * Vai para a página [t] e confere em seguida: durante o processamento do Refluxo a lista é
     * atualizada várias vezes e o pedido de rolagem podia se perder (o toque lateral falhava).
     */
    /**
     * Onde o começo da página fica ao trocar de página no formato vertical: no Refluxo, no topo da tela
     * (a lista tem uma margem de 30 dp acima, que deixava aparecer o fim da página anterior).
     */
    private fun pageTopY(): Int = 0 // Original, quadrinhos e Refluxo: a página que entra fica com o topo no topo da tela (com ou sem zoom)

    /** Onde o topo da página [v] fica ao entrar: topo da tela; fotos entram com o centro da foto no centro da tela. */
    private fun entryTop(v: View?): Int = if (docIsImage && v != null) (list.height - v.height) / 2 else pageTopY()

    /** Deslocamento para scrollToPositionWithOffset da página [t] (foto: altura estimada pela proporção da imagem). */
    private fun entryOffset(t: Int): Int {
        if (!docIsImage) return pageTopY() - list.paddingTop
        if (fullPageItems) return -list.paddingTop // foto com zoom <= 1: o item já ocupa a tela toda (a imagem é centralizada dentro dele)
        val sz = sizes.getOrNull(t)
        val h = if (sz != null && sz[0] > 0) verticalPageSize(sz).second else 0
        return (list.height - h) / 2 - list.paddingTop
    }

    private fun turnTo(t: Int) {
        val off = if (isBook) 0 else entryOffset(t)
        lm().scrollToPositionWithOffset(t, off)
        // confere uma vez: se a lista ficou parada fora da página, repete o pedido
        list.postDelayed({
            if ((list.adapter?.itemCount ?: 0) > t &&
                list.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                lm().findFirstVisibleItemPosition() != t
            ) lm().scrollToPositionWithOffset(t, off)
            else if (docIsImage && !isBook) list.post { alignToPage(t) } // foto: acerta o centro com a altura real
        }, 80)
    }

    /**
     * Quadrinhos com zoom, formato vertical: a página que entra pelo toque lateral aparece na mesma
     * posição relativa (topo, meio, base…) da que saiu.
     */
    private fun comicStepVertical(delta: Int, count: Int, entryFrac: Float = -1f) {
        // referência: o topo da tela (y = 0), o mesmo alvo do encaixe após o deslize; a posição relativa
        // dentro da página (0 = topo ... 1 = base) é levada para a página que entra
        val vpH = list.height
        val first = lm().findFirstVisibleItemPosition().coerceAtLeast(0)
        val fv = lm().findViewByPosition(first)
        val cur = (if (fv != null && fv.bottom < list.height * 0.25f) first + 1 else first).coerceIn(0, count - 1)
        val cv = lm().findViewByPosition(cur)
        val range = if (cv != null) cv.height - vpH else 0
        val frac = if (entryFrac >= 0f) entryFrac
        else if (cv != null && range > 0) ((0 - cv.top).toFloat() / range).coerceIn(0f, 1f) else 0f
        val t = (cur + delta).coerceIn(0, count - 1)
        if (t == cur) return
        val tv = lm().findViewByPosition(t)
        // a página vizinha costuma estar fora da tela (páginas altas com zoom): então não está na lista ainda.
        // Calcula onde ela ficaria: altura pela proporção da imagem e o espaço de 6 dp entre as páginas
        val sz = sizes.getOrNull(t)
        val estH = if (sz != null && sz[0] > 0) verticalPageSize(sz).second else 0
        val gap = dp(6)
        val tvTop: Int
        val tvH: Int
        if (tv != null) {
            tvTop = tv.top
            tvH = tv.height
        } else if (cv != null && estH > 0) {
            tvH = estH
            tvTop = if (t > cur) cv.top + cv.height + gap else cv.top - gap - estH
        } else {
            turnTo(t)
            return
        }
        val newRange = tvH - vpH
        // foto: entra com o centro dela no centro da tela (qualquer zoom); páginas e quadrinhos: mesma posição relativa
        val imgT = if (docIsImage) (vpH - tvH) / 2 else 0
        val newOff = if (docIsImage) 0 else if (newRange > 0) (frac * newRange).toInt() else 0
        snapAfterFling = false
        alignTarget = -1
        if (docIsImage) hScroll.smoothScrollTo(((listWidth - hScroll.width) / 2).coerceAtLeast(0), 0)
        list.smoothScrollBy(0, tvTop + newOff - imgT, null, 140)
        list.postDelayed({
            if (list.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@postDelayed
            val v2 = lm().findViewByPosition(t)
            if (v2 == null) {
                lm().scrollToPositionWithOffset(t, imgT - newOff - list.paddingTop)
            } else {
                val d = v2.top + newOff - (if (docIsImage) (vpH - v2.height) / 2 else 0)
                if (abs(d) > 1) list.scrollBy(0, d)
            }
        }, 450)
    }

    /** Quadrinhos com zoom, formato horizontal: a página nova entra com a mesma rolagem vertical relativa. */
    private fun keepBookVerticalPos(cur: Int, t: Int) {
        val sv = lm().findViewByPosition(cur) as? ScrollView ?: return
        val child = sv.getChildAt(0) ?: return
        val range = child.height - sv.height
        val frac = if (range > 0) (sv.scrollY.toFloat() / range).coerceIn(0f, 1f) else 0f
        val apply = Runnable {
            val nv = lm().findViewByPosition(t) as? ScrollView
            val c = nv?.getChildAt(0)
            if (nv != null && c != null) {
                val r = c.height - nv.height
                nv.scrollTo(0, if (r > 0) (frac * r).toInt() else 0)
            }
        }
        for (d in longArrayOf(20, 80, 200, 400, 700)) list.postDelayed(apply, d)
    }

    /** Toque na borda: vai para a página seguinte (+1) ou anterior (-1), em qualquer modo e formato. */
    private fun pageStep(delta: Int) {
        val count = list.adapter?.itemCount ?: 0
        if (count == 0) return
        if (!isBook && !reflowMode && zoom > 1f) { // Original (PDF e quadrinhos) com zoom
            comicStepVertical(delta, count)
            return
        }
        if (!isBook) {
            val first = lm().findFirstVisibleItemPosition().coerceAtLeast(0)
            val t = verticalTarget(delta, count)
            if (t == first && delta > 0) return
            // a nova página mantém a posição lateral (zoom e centralização) da anterior
            val tv = lm().findViewByPosition(t)
            // no Refluxo vertical, enquanto o texto ainda está sendo processado, as páginas mudam de
            // altura o tempo todo: aí o salto direto (que funciona) vale mais que o deslizamento
            val loadingVertical = reflowMode && !pagesComplete
            if (loadingVertical) {
                glideToPage(t)
            } else if (tv != null) {
                slideBy(0, tv.top - entryTop(tv), t, false)
            } else {
                turnTo(t)
            }
            return
        }
        // página atual = a que ocupa mais da tela (não depende do auxiliar de encaixe)
        var cur = lm().findFirstVisibleItemPosition().coerceAtLeast(0)
        val fv = lm().findViewByPosition(cur)
        if (fv != null && fv.right < list.width / 2) cur++
        cur = cur.coerceIn(0, count - 1)
        val t = (cur + delta).coerceIn(0, count - 1)
        if (t == cur) return
        if ((docIsComic || !reflowMode) && zoom > 1f && !docIsImage) keepBookVerticalPos(cur, t)
        val first = lm().findFirstVisibleItemPosition()
        val v0 = lm().findViewByPosition(first)
        if (v0 != null) {
            slideBy(v0.left + (t - first) * list.width, 0, t, true)
        } else {
            turnTo(t)
        }
        // modo original: mantém a centralização (deslocamento horizontal) ajustada no zoom;
        // só no refluxo volta ao início
        if (isBook && reflowMode) hScroll.scrollTo(0, 0)
        // foto: o toque lateral pode trocar por salto direto (sem fim de rolagem): confere o centro da foto que entrou
        if (docIsImage) for (d in longArrayOf(250, 600, 1100)) list.postDelayed({ centerImageIfNew() }, d)
    }

    /**
     * Troca de página pelo toque: um rápido deslizamento (a mesma rolagem do deslize, que não se perde
     * quando a lista está sendo atualizada) até a página [t]; se não chegar, salta direto.
     */
    private fun slideBy(dx: Int, dy: Int, t: Int, snap: Boolean) {
        if (dx == 0 && dy == 0) return
        snapAfterFling = snap
        alignTarget = t
        // no Refluxo horizontal a página que entra começa no topo (a rolagem interna da página é zerada)
        if (reflowMode && isBook) {
            main.removeCallbacks(resetTopOff)
            resetPageTop = true
            main.postDelayed(resetTopOff, 700)
        }
        list.smoothScrollBy(dx, dy, null, 140)
        list.postDelayed({
            if (alignTarget == t && list.scrollState == RecyclerView.SCROLL_STATE_IDLE) alignToPage(t)
        }, 450)
    }

    /**
     * Rolagem um pouco mais lenta até a página [t] (Refluxo vertical em processamento): o deslizador
     * recalcula a distância a cada quadro, então acompanha as páginas que mudam de altura enquanto o
     * texto é processado. Ao parar, o alinhamento exato é conferido (alignToPage).
     */
    private var glideSeq = 0

    // Durante um salto, as atualizações da lista (páginas que acabaram de ser processadas) ficam em
    // espera: com a lista mudando o tempo todo a rolagem não estabilizava na página de destino.
    private var uiPaused = false
    private val pausedChanges = LinkedHashSet<Int>()

    private fun notifyPage(i: Int) {
        if (uiPaused) pausedChanges.add(i) else reflowAdapter.notifyItemChanged(i)
    }

    private fun resumeUi() {
        if (!uiPaused) return
        uiPaused = false
        val l = ArrayList(pausedChanges)
        pausedChanges.clear()
        for (i in l) if (i < pages.size) reflowAdapter.notifyItemChanged(i)
    }

    /** Fim do salto: libera o processamento e as atualizações, e confere o alinhamento final. */
    /**
     * O texto selecionável de uma página antiga mantém o foco; a cada atualização da lista o
     * LinearLayoutManager se ancora nessa página e devolve a lista ao ponto de partida. Tira o foco.
     */
    private fun dropFocus() {
        val old = list.descendantFocusability
        list.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        list.focusedChild?.clearFocus()
        list.clearFocus()
        list.descendantFocusability = old
    }

    private fun endGlide(t: Int) {
        focusLock = -1
        resumeUi()
        list.post { alignToPage(t) }
    }

    /**
     * Confere a chegada à página [t] após a rolagem rápida: se ela parou antes (a lista é atualizada o
     * tempo todo durante o processamento e podia interromper a rolagem), repete o pedido.
     */
    private fun watchGlide(seq: Int, t: Int, fast: Boolean, retries: Int, waits: Int = 16) {
        list.postDelayed({
            if (seq != glideSeq) return@postDelayed // outro salto, ou o usuário tocou na tela
            if (list.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                if (waits > 0) watchGlide(seq, t, fast, retries, waits - 1)
                else {
                    focusLock = -1
                    resumeUi()
                }
                return@postDelayed
            }
            if (lm().findFirstVisibleItemPosition() == t) {
                endGlide(t)
            } else if (retries > 0) {
                glideToPage(t, fast, retries - 1)
            } else {
                endGlide(t)
            }
        }, 400)
    }

    /**
     * Salto para uma página distante durante o processamento do Refluxo (link do índice, botão da
     * página, botão voltar). Em vez da rolagem do Android (que anda em blocos de 10.000 px e podia
     * passar direto pela página, indo e voltando conforme a altura das páginas no caminho), faz o
     * salto direto e o repete até a lista ficar na página: as atualizações da lista ficam em espera
     * e o processamento se concentra no destino até lá.
     */
    private fun jumpToPage(t: Int, tries: Int = 8) {
        val seq = ++glideSeq
        focusLock = t
        reflowFocus = t
        uiPaused = true
        if (reflowMode && isBook) {
            main.removeCallbacks(resetTopOff)
            resetPageTop = true
            main.postDelayed(resetTopOff, 2000)
        }
        applyJump(t)
        watchJump(seq, t, tries)
    }

    private fun applyJump(t: Int) {
        if ((list.adapter?.itemCount ?: 0) <= t) return
        dropFocus()
        lm().scrollToPositionWithOffset(t, if (isBook) 0 else entryOffset(t))
        if (reflowMode && isBook) hScroll.scrollTo(0, 0)
    }

    private fun watchJump(seq: Int, t: Int, tries: Int, waits: Int = 20) {
        list.postDelayed({
            if (seq != glideSeq) {
                return@postDelayed // outro salto, ou o usuário tocou na tela
            }
            if (list.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                if (waits > 0) watchJump(seq, t, tries, waits - 1) else endGlide(t)
                return@postDelayed
            }
            val tv = lm().findViewByPosition(t)
            val ok = lm().findFirstVisibleItemPosition() == t && tv != null &&
                (if (isBook) abs(tv.left) <= 1 else abs(tv.top - entryTop(tv)) <= 1)
            if (ok || tries <= 0) {
                endGlide(t)
            } else {
                applyJump(t)
                watchJump(seq, t, tries - 1)
            }
        }, 120)
    }

    private fun glideToPage(t: Int, fast: Boolean = false, retries: Int = 3) {
        val seq = ++glideSeq
        if (reflowMode && !pagesComplete) {
            // as páginas por onde a rolagem passa NÃO viram prioridade (isso mudava a altura delas no
            // meio do caminho e a rolagem não estabilizava): o processamento se concentra no destino
            focusLock = t
            reflowFocus = t
            uiPaused = true
        }
        if (reflowMode && isBook) {
            // a página que entra começa no topo (zera a rolagem interna dela ao aparecer)
            main.removeCallbacks(resetTopOff)
            resetPageTop = true
            main.postDelayed(resetTopOff, if (fast) 2000 else 700)
        }
        val sc = object : LinearSmoothScroller(this) {
            override fun getVerticalSnapPreference() = SNAP_TO_START
            override fun getHorizontalSnapPreference() = SNAP_TO_START
            override fun calculateDyToMakeVisible(view: View, snapPreference: Int): Int {
                val l = layoutManager ?: return 0
                if (!l.canScrollVertically()) return 0
                val lp = view.layoutParams as RecyclerView.LayoutParams
                return pageTopY() - (l.getDecoratedTop(view) - lp.topMargin)
            }
            // salto para uma página distante: percorre rápido (a distância pode ser de dezenas de páginas)
            override fun calculateSpeedPerPixel(displayMetrics: android.util.DisplayMetrics) =
                if (fast) 0.002f else 0.12f
            override fun calculateTimeForDeceleration(dx: Int) = if (fast) 120 else 260
        }
        sc.targetPosition = t
        alignTarget = t
        lm().startSmoothScroll(sc)
        watchGlide(seq, t, fast, retries)
    }

    /** Página de destino de uma troca por toque: ao parar a rolagem, ajusta o alinhamento exato. */
    private var alignTarget = -1
    private var resetPageTop = false
    private val resetTopOff = Runnable { resetPageTop = false }

    /** Deixa o começo da página [t] exatamente no começo da tela (esquerda no horizontal, topo no vertical). */
    private fun alignToPage(t: Int) {
        alignTarget = -1
        if (t < 0 || (list.adapter?.itemCount ?: 0) <= t) return
        if (docIsImage) list.postDelayed({ centerImageIfNew() }, 150) // salto direto não gera fim de rolagem: centraliza a foto que entrou
        val tv = lm().findViewByPosition(t)
        if (tv == null) {
            lm().scrollToPositionWithOffset(t, if (isBook) 0 else entryOffset(t))
            return
        }
        if (isBook) {
            if (reflowMode) (tv as? ScrollView)?.scrollTo(0, 0)
            if (tv.left != 0) list.scrollBy(tv.left, 0)
        } else {
            val d = tv.top - entryTop(tv)
            if (abs(d) > 1) list.scrollBy(0, d)
        }
    }

    /** Vira a página no formato horizontal (usado com zoom no modo original). */
    private fun turnPage(delta: Int) {
        val count = list.adapter?.itemCount ?: 0
        if (count == 0) return
        val cur = currentPage()
        val t = (cur + delta).coerceIn(0, count - 1)
        if (t == cur) return
        lm().scrollToPositionWithOffset(t, 0)
        // mantém a centralização (deslocamento horizontal) ajustada ao trocar de página
    }

    /** Página a lembrar: no vertical, a que está no topo da tela (como a restauração a coloca). */
    private fun pageToSave(): Int {
        if (isBook) return currentPage()
        val count = list.adapter?.itemCount ?: 0
        val first = lm().findFirstVisibleItemPosition().coerceAtLeast(0)
        val v = lm().findViewByPosition(first)
        // se quase toda a página do topo já saiu da tela, o que se lê é a seguinte
        val p = if (v != null && v.bottom < list.height * 0.25f) first + 1 else first
        return p.coerceIn(0, (count - 1).coerceAtLeast(0))
    }

    private val savePageRunnable = Runnable { savePage() }

    /** Guarda a página pouco depois de parar de mexer, para não depender de o app fechar direito. */
    private fun schedulePageSave() {
        if (!rememberPage) return
        main.removeCallbacks(savePageRunnable)
        main.postDelayed(savePageRunnable, 700)
    }

    /** Chave da página lembrada: o ODT tem uma para o modo Aproximado e outra para o Refluxo (as páginas diferem). */
    private fun pageKey(): String = if (docIsOdt && odtApprox) currentKey + "|ap" else currentKey

    private fun savePage(sync: Boolean = false) {
        if (!rememberPage || currentUri == null || pendingPage >= 0) return
        if ((list.adapter?.itemCount ?: 0) == 0 || list.layoutManager == null) return
        if (offPending) return // ainda ajustando a altura lembrada: não sobrescreve
        val pg = pageToSave()
        val e = getSharedPreferences("leitor", MODE_PRIVATE).edit().putInt(pageKey(), pg).putFloat(pageKey() + "|off", offsetToSave(pg))
        if (sync) e.commit() else e.apply()
    }

    private var pendingOff = 0f // fração (0..1) da altura da página lembrada, a restaurar
    private var offSeq = 0
    private var offPending = false

    /** Quanto da página [pg] já passou do topo da tela (0..1): no Vertical pela lista, no Horizontal pela rolagem da própria página. */
    private fun offsetToSave(pg: Int): Float {
        if (docIsImage) return 0f
        return try {
            val v = lm().findViewByPosition(pg) ?: return 0f
            if (isBook) {
                val sv = v as? ScrollView ?: return 0f
                val h = sv.getChildAt(0)?.height ?: 0
                if (h <= 0) 0f else (sv.scrollY.toFloat() / h).coerceIn(0f, 0.999f)
            } else {
                if (v.height <= 0) 0f else ((entryTop(v) - v.top).toFloat() / v.height).coerceIn(0f, 0.999f)
            }
        } catch (_: Throwable) { 0f }
    }

    /** Depois de abrir na página lembrada, vai até a mesma altura em que o arquivo foi fechado (Vertical e Horizontal). */
    private fun applyRememberedOffset(p: Int, frac: Float) {
        val seq = ++offSeq
        offPending = true
        fun step(tries: Int, finalPass: Boolean) {
            list.postDelayed({
                if (seq != offSeq) return@postDelayed
                val v = lm().findViewByPosition(p)
                val loadedOk = !reflowMode || pages.getOrNull(p)?.loaded != false
                var done = false
                if (v != null && loadedOk && list.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                    if (isBook) {
                        val sv = v as? ScrollView
                        val h = sv?.getChildAt(0)?.height ?: 0
                        if (sv != null && h > 0) {
                            sv.scrollTo(0, (frac * h).toInt())
                            done = true
                        }
                    } else if (v.height > 0) {
                        lm().scrollToPositionWithOffset(p, entryOffset(p) - (frac * v.height).toInt())
                        done = true
                    }
                }
                if (done) {
                    if (!finalPass) step(1, true) else offPending = false // confere de novo logo depois: a página pode ter mudado de altura
                } else if (tries > 0) step(tries - 1, finalPass) else offPending = false
            }, if (finalPass) 300L else 50L)
        }
        step(200, false)
    }

    private fun docKey(uri: Uri): String {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) {
        }
        // nome para exibir, sem a extensão .pdf
        val mime = try { contentResolver.getType(uri) } catch (_: Exception) { null }
        val lowName = (name ?: uri.lastPathSegment ?: "").lowercase()
        docIsComic = lowName.endsWith(".cbz") || lowName.endsWith(".cbr") || lowName.endsWith(".cb7") ||
            mime == "application/x-cb7" || mime == "application/x-7z-compressed" ||
            mime == "application/vnd.comicbook+zip" || mime == "application/vnd.comicbook-rar" ||
            mime == "application/x-cbz" || mime == "application/x-cbr"
        val ext = lowName.substringAfterLast('.', "")
        slideKind = if (docIsComic) "" else when {
            ext == "pptx" || mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "PPTX"
            ext == "ppt" || mime == "application/vnd.ms-powerpoint" -> "PPT"
            ext == "odp" || mime == "application/vnd.oasis.opendocument.presentation" -> "ODP"
            else -> ""
        }
        if (slideKind.isNotEmpty()) docIsComic = true
        docKind = if (docIsComic) "" else when {
            ext == "azw" || ext == "azw3" || mime == "application/vnd.amazon.ebook" -> "AZW"
            ext == "mobi" || mime == "application/x-mobipocket-ebook" -> "MOBI"
            ext == "rtf" || mime == "application/rtf" || mime == "text/rtf" -> "RTF"
            else -> ""
        }
        docIsMobi = docKind == "MOBI" || docKind == "AZW"
        docIsEpub = docKind.isNotEmpty() || !docIsComic && (mime == "application/epub+zip" ||
            (name ?: uri.lastPathSegment ?: "").lowercase().endsWith(".epub"))
        docIsDocx = mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
            (name ?: uri.lastPathSegment ?: "").lowercase().endsWith(".docx")
        docIsDoc = docKind.isEmpty() && (mime == "application/msword" ||
            (name ?: uri.lastPathSegment ?: "").lowercase().endsWith(".doc"))
        if (docIsDoc) docIsDocx = true
        docIsOdt = !docIsComic && (mime == "application/vnd.oasis.opendocument.text" ||
            (name ?: uri.lastPathSegment ?: "").lowercase().endsWith(".odt"))
        if (docIsOdt) docIsDocx = true
        docIsTxt = !docIsComic && !docIsEpub && !docIsDoc && !docIsOdt && !docIsDocx &&
            (mime == "text/plain" || lowName.endsWith(".txt"))
        if (docIsTxt) { docIsDoc = true; docIsDocx = true } // mesmo painel e comportamento do DOC
        val imgExtRe = Regex("(?i)\\.(jpg|jpeg|png|gif|webp|avif|svg|heic|heif|hif|ico)$")
        docIsImage = !docIsComic && !docIsEpub && !docIsDocx && !docIsDoc && !docIsOdt &&
            (imgExtRe.containsMatchIn(name ?: uri.lastPathSegment ?: "") ||
                (mime != null && mime.startsWith("image/") && mime != "image/*"))
        if (docIsImage) docIsComic = true // reaproveita o visualizador e os gestos dos quadrinhos
        val rawName = name ?: uri.lastPathSegment ?: ""
        currentExt = Regex("(?i)\\.(pdf|epub|mobi|azw3|azw|rtf|pptx|ppt|odp|docx|doc|odt|txt|cbz|cbr|cb7|jpg|jpeg|png|gif|webp|avif|svg|heic|heif|hif|ico)$").find(rawName)?.groupValues?.get(1)?.lowercase() ?: ""
        currentName = rawName.replace(Regex("(?i)\\.(pdf|epub|mobi|azw3|azw|rtf|pptx|ppt|odp|docx|doc|odt|txt|cbz|cbr|cb7|jpg|jpeg|png|gif|webp|avif|svg|heic|heif|hif|ico)$"), "")
        currentFullName = if (rawName.isBlank()) "" else if (currentExt.isNotEmpty()) rawName else rawName + "." + when {
            docIsImage -> "jpg"
            docIsComic -> slideKind.lowercase().ifEmpty { "cbz" }
            docKind.isNotEmpty() -> docKind.lowercase()
            docIsEpub -> "epub"
            docIsTxt -> "txt"
            docIsDoc -> "doc"
            docIsOdt -> "odt"
            docIsDocx -> "docx"
            else -> "pdf"
        }
        // o nome do PDF aparece na lista de apps recentes, para distinguir as janelas
        try { setTaskDescription(android.app.ActivityManager.TaskDescription(currentName)) } catch (_: Throwable) {}
        return "pg_" + (name ?: uri.toString()) + "|" + size
    }

    // ------------------------------------------------------------------ links

    private fun openTarget(id: Int, targets: List<LinkTarget>) {
        lastLinkTap = SystemClock.uptimeMillis()
        val t = targets.getOrNull(id) ?: return
        val uri = t.uri
        if (uri != null) openUrl(uri) else goToPage(t.page)
    }

    private fun goToPage(n: Int) {
        val count = list.adapter?.itemCount ?: 0
        if (n < 0 || n >= count) {
            Toast.makeText(this, "Essa página ainda não foi carregada.", Toast.LENGTH_SHORT).show()
            return
        }
        backStack.add(currentPage())
        if (reflowMode && !pagesComplete) {
            // durante o processamento do Refluxo o salto direto se perdia (a lista é atualizada o
            // tempo todo): usa a rolagem rápida até a página, que acompanha as mudanças de altura
            jumpToPage(n)
        } else {
            lm().scrollToPositionWithOffset(n, 0)
        }
        // modo Original: mantém a centralização ajustada ao seguir o link; no Refluxo volta ao início
        if (reflowMode) hScroll.scrollTo(0, 0)
    }

    private fun openUrl(raw: String) {
        val text = raw.trim()
        val u = Uri.parse(if (text.contains(":")) text else "http://$text")
        val scheme = u.scheme?.lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "mailto" && scheme != "tel") {
            Toast.makeText(this, "Link não suportado.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, u))
        } catch (e: Exception) {
            Toast.makeText(this, "Nenhum aplicativo abre este link.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Janela com o texto da página, para marcar e copiar quando a seleção direta
     * não iniciar. "Copiar página" copia tudo de uma vez.
     */
    private fun showTextDialog(pageIdx: Int) {
        val pt = pages.getOrNull(pageIdx) ?: return
        val tv = TextView(this).apply {
            text = pt.text
            textSize = 17f
            typeface = Typeface.SERIF
            setLineSpacing(0f, 1.3f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextIsSelectable(true)
        }
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this)
            .setTitle("Página ${pageIdx + 1}: marque o texto")
            .setView(sv)
            .setPositiveButton("Fechar", null)
            .setNeutralButton("Copiar página") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Página ${pageIdx + 1}", pt.text))
                Toast.makeText(this, "Texto da página copiado.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ------------------------------------------------------------------ abrir PDF

    private fun open(uri: Uri) {
        if (!hasPdf) {
            hasPdf = true
            windowsWithPdf++
        }
        savePage() // guarda a página do arquivo anterior
        saveCenter() // ... e a centralização dele
        if (currentUri != uri) {
            wordCache.clear()
            pageInfo.clear()
            infoRequested.clear()
            bmpCache.evictAll()
            pageTexts.clear()
            pageFolded.clear()
            searchDocUri = null
            resultsDlg?.dismiss()
            searchToken++
            hlPage = -1
        }
        clearSelection()
        currentUri = uri
        txtHome = false
        currentKey = docKey(uri)
        odtUri = if (docIsOdt) uri else null
        odtApprox = docIsOdt // ODT abre no modo Aproximado
        pendingFrac = -1f
        if (currentFullName.isNotBlank()) addRecent(uri, currentFullName)
        swipeLock = false
        applySwipeLock()
        backStack.clear()
        // ajustes deste PDF: cada "Lembrar" começa em Não e só vale se foi marcado neste mesmo PDF
        val dp0 = getSharedPreferences("leitor", MODE_PRIVATE)
        rememberPage = dp0.getBoolean(dk("remP"), false)
        keepZoom = dp0.getBoolean(dk("remZ"), false)
        keepMode = dp0.getBoolean(dk("remM"), false)
        keepLayout = dp0.getBoolean(dk("remL"), false)
        keepNight = dp0.getBoolean(dk("remN"), false)
        keepRot = dp0.getBoolean(dk("remR"), false)
        scanFigs = dp0.getBoolean(dk("scanFigs"), false)
        if (docIsImage) { // fotos: sem configurações lembradas
            rememberPage = false; keepZoom = false; keepMode = false; keepLayout = false; keepNight = false; keepRot = false
        }
        rotation = if (keepRot) dp0.getInt(dk("rot"), 0).coerceIn(0, 3) else 0
        applyRotation()
        pendingPage = if (rememberPage) dp0.getInt(pageKey(), -1) else -1
        pendingOff = if (rememberPage && pendingPage >= 0) dp0.getFloat(pageKey() + "|off", 0f).coerceIn(0f, 0.999f) else 0f
        offSeq++
        offPending = false
        if (pagesUri != uri) {
            pages.clear()
            reflowTargets.clear()
            pagesUri = null
            pagesComplete = false
        }
        hScroll.scrollTo(0, 0)
        origScrollX = if (keepZoom) dp0.getInt(dk("scrollX"), 0).coerceAtLeast(0) else 0
        // aplica os ajustes lembrados deste PDF (ou o padrão)
        val savedReflow = keepMode && dp0.getBoolean(dk("reflow"), false)
        val newReflow = !docIsComic && !(docIsOdt && odtApprox) && (docIsEpub || docIsDocx || savedReflow)
        val newLayout = if (docIsImage) dp0.getInt("imgLayout", 1).coerceIn(0, 1)
        else if (keepLayout) dp0.getInt(dk("layout"), 1).coerceIn(0, 1) else 1
        val newZoom = if (keepZoom) dp0.getFloat(dk("zoom"), 1f).coerceIn(ZOOM_MIN, ZOOM_MAX) else 1f
        val newText = if (keepZoom) dp0.getFloat(dk("textSp"), TEXT_DEFAULT).coerceIn(TEXT_MIN, TEXT_MAX) else TEXT_DEFAULT
        val newNight = keepNight && dp0.getBoolean(dk("night"), false)
        val changed = newReflow != reflowMode || newLayout != pageLayout ||
            newZoom != zoom || newText != textSp || newNight != night
        reflowMode = newReflow
        night = newNight
        pageLayout = newLayout
        zoom = newZoom
        textSp = newText
        if (changed) {
            applyMode()
            applyTheme()
            updateLabels()
        }
        applyListPadding()
        updateLabels()
        show()
        if (!reflowMode && origScrollX > 0) {
            // volta à centralização lembrada deste PDF
            val x = origScrollX
            if (changed) hScroll.doOnNextLayout { hScroll.scrollTo(x, 0) }
            else hScroll.post { hScroll.scrollTo(x, 0) }
        }
    }

    private fun show() {
        val uri = currentUri ?: return
        val token = ++loadToken
        loadPct = -1
        refreshLoadIndicator()
        clearSelection()
        val t0 = SystemClock.uptimeMillis()
        closeRenderer()
        if (docIsComic) showComic(uri, token)
        else if (docIsOdt && odtApprox) showOdtApprox(uri, token)
        else if (docIsEpub || docIsDocx) showEpub(uri, token)
        else if (reflowMode) showReflow(uri, token) else showOriginal(uri, token)
    }

    private fun showReflow(uri: Uri, token: Int) {
        if (pagesUri == uri && pagesComplete) {
            reflowAdapter.notifyDataSetChanged()
            status.text = "${pages.size} páginas · refluxo"
            loadPct = -1
            restorePending()
            pendingPage = -1
            updatePageIndicator()
            return
        }
        uiPaused = false
        pausedChanges.clear()
        focusLock = -1
        // voltou ao Refluxo antes do carregamento terminar: continua de onde parou (páginas já extraídas ficam)
        val resume = pagesUri == uri && pages.isNotEmpty() && !pagesComplete
        if (!resume) {
            pages.clear()
            reflowTargets.clear()
        }
        pagesUri = uri
        pagesComplete = false
        val seedPages: List<PageText> = if (resume) ArrayList(pages) else emptyList()
        val seedTargets: List<LinkTarget> = if (resume) ArrayList(reflowTargets) else emptyList()
        reflowAdapter.notifyDataSetChanged()
        status.text = "Abrindo…"
        if (resume) {
            val ld = seedPages.count { it.loaded }
            loadPct = if (seedPages.isNotEmpty()) (100L * ld / seedPages.size).toInt().coerceAtMost(99) else -1
            restorePending()
            updatePageIndicator()
        }
        // veio do modo Original: o número de páginas já é conhecido, então as páginas aparecem na hora
        val knownCount = if (!resume && !docIsComic && sizesUri == uri) sizes.size else 0
        if (knownCount > 0) {
            for (k in 0 until knownCount) pages.add(PageText("", emptyList(), false))
            reflowAdapter.notifyDataSetChanged()
            status.text = "Carregando… 0 de $knownCount páginas"
            restorePending()
            updatePageIndicator()
        }
        val scanFigsNow = scanFigs
        figUri = uri
        val cacheFile = reflowCacheFile(if (scanFigsNow) currentKey + "|figs6" else currentKey)
        val imgDir = File(cacheFile.parentFile, "img_" + cacheFile.name.removeSuffix(".bin")) // figuras extraídas do PDF
        val startHint = pendingPage // página em que você está: é extraída primeiro

        Thread {
            try {
                val tr0 = SystemClock.uptimeMillis()
                // 1) texto já extraído numa abertura anterior: abre na hora
                val cached = readReflowCache(cacheFile)
                if (cached != null) {
                    main.post {
                        if (token != loadToken) return@post
                        pages.clear()
                        reflowTargets.clear()
                        reflowTargets.addAll(cached.targets)
                        pages.addAll(cached.pages)
                        reflowAdapter.notifyDataSetChanged()
                        status.text = "${pages.size} páginas · refluxo"
                        pagesComplete = true
                        loadPct = -1
                        restorePending()
                        pendingPage = -1
                        updatePageIndicator()
                    }
                    return@Thread
                }

                // 2) extração: começa pela página atual e depois completa o resto
                // (com o documento já aberto, não há cópia: a extração usa a barra inteira)
                val base = if (synchronized(docLock) { sharedDoc != null && sharedDocUri == uri }) 0 else 30
                if (seedPages.isEmpty()) setLoad(token, 0)
                val stripper = LinkStripper().apply { sortByPosition = true }
                val targets = ArrayList<LinkTarget>(seedTargets)
                // abre já: o número de páginas vem do leitor nativo (rápido), enquanto o arquivo é copiado e analisado
                var early = -1
                if (seedPages.isEmpty() && knownCount <= 0) try {
                    contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                        val r = PdfRenderer(fd)
                        early = r.pageCount
                        r.close()
                    }
                } catch (_: Throwable) {
                    early = -1
                }
                if (early > 0) {
                    main.post {
                        if (token != loadToken) return@post
                        if (pages.isEmpty()) {
                            for (k in 0 until early) pages.add(PageText("", emptyList(), false))
                            reflowAdapter.notifyDataSetChanged()
                            status.text = "Carregando… 0 de $early páginas"
                            restorePending()
                            updatePageIndicator()
                        }
                    }
                }
                val te0 = SystemClock.uptimeMillis()
                val total = synchronized(docLock) { ensureDoc(uri, token).numberOfPages }
                val start = if (startHint in 0 until total) startHint else 0
                main.post {
                    if (token != loadToken) return@post
                    if (pages.size != total) {
                        pages.clear()
                        for (k in 0 until total) pages.add(PageText("", emptyList(), false))
                        reflowAdapter.notifyDataSetChanged()
                        restorePending()
                    }
                    status.text = "Carregando… 0 de $total páginas"
                    updatePageIndicator()
                }
                val local = arrayOfNulls<PageText>(total)
                var withText = 0
                var done = 0
                // ordem de extração: sempre a página mais próxima de onde você está agora (para a frente
                // e para trás), acompanhando as trocas de página enquanto o Refluxo é processado
                reflowFocus = start
                val finished = BooleanArray(total)
                // continuação: páginas já extraídas antes da troca de modo não são refeitas
                for (i in 0 until minOf(seedPages.size, total)) {
                    val sp = seedPages[i]
                    if (sp.loaded) {
                        local[i] = sp
                        finished[i] = true
                        done++
                        if (sp.text.isNotBlank()) withText++
                    }
                }
                if (done >= total) {
                    main.post {
                        if (token != loadToken) return@post
                        pagesComplete = true
                        pendingPage = -1
                        status.text = "$total páginas · refluxo"
                        loadPct = -1
                        refreshLoadIndicator()
                        resumeUi()
                    }
                }
                // extração em paralelo: dois trabalhadores, cada um com sua própria cópia aberta do PDF
                // (o documento do PDFBox não aceita uso simultâneo). Os links são lidos um a um no
                // documento compartilhado, para os números dos links continuarem em ordem.
                val doneA = java.util.concurrent.atomic.AtomicInteger(done)
                val withTextA = java.util.concurrent.atomic.AtomicInteger(withText)
                val claimLock = Any()
                val pdfFile = docFile ?: File(cacheDir, "atual.pdf")
                val chan = docChannel
                val chanLen = docChLen
                val openMine: () -> PDDocument = {
                    if (chan != null) {
                        val ps = com.tom_roush.pdfbox.pdfparser.PDFParser(FdAccess(chan, chanLen))
                        ps.parse()
                        ps.getPDDocument()
                    } else PDDocument.load(pdfFile)
                }
                val runWorker: (Int) -> Unit = worker@{ wid ->
                    var myDoc: PDDocument? = null
                    // o trabalhador 0 começa já nas primeiras páginas, usando o documento compartilhado (já aberto);
                    // só depois abre a sua cópia própria (abrir a cópia de um PDF grande leva segundos e atrasava
                    // a exibição da página atual). O trabalhador 1 abre a sua cópia desde o início.
                    var triedOwn = wid == 0
                    try {
                        if (wid != 0) {
                            try {
                                myDoc = openMine()
                            } catch (t: Throwable) {
                                myDoc = null
                                return@worker
                            }
                        }
                        val myStripper = LinkStripper().apply {
                            sortByPosition = true
                            captureImages = true
                        }
                        var sinceOpen = 0
                        var sharedDone = 0
                        while (true) {
                            if (token != loadToken) return@worker
                            if (wid == 0 && triedOwn && myDoc == null && sharedDone >= 2) {
                                triedOwn = false // 2 páginas já aparecem: agora abre a cópia própria
                                myDoc = try { openMine() } catch (_: Throwable) { null }
                                sinceOpen = 0
                                triedOwn = true
                                sharedDone = -1000000 // não tenta de novo
                            }
                            // o PDFBox guarda na memória tudo o que já leu: reabre a cópia de tempos em tempos
                            // para liberar a memória (com a memória cheia a extração fica várias vezes mais lenta)
                            if (myDoc != null && sinceOpen >= 60) {
                                try { myDoc?.close() } catch (_: Throwable) {}
                                myDoc = null
                                myDoc = try { openMine() } catch (_: Throwable) { null }
                                sinceOpen = 0
                                if (myDoc == null && wid != 0) return@worker
                            }
                            var i = -1
                            var links: List<PageLink> = emptyList()
                            synchronized(claimLock) {
                                val f = reflowFocus.coerceIn(0, total - 1)
                                var sel = -1
                                var dist = 0
                                while (sel < 0 && dist < total) {
                                    if (f + dist < total && !finished[f + dist]) sel = f + dist
                                    else if (f - dist >= 0 && !finished[f - dist]) sel = f - dist
                                    dist++
                                }
                                if (sel >= 0) {
                                    finished[sel] = true
                                    i = sel
                                    val before = targets.size
                                    links = synchronized(docLock) {
                                        val doc = ensureDoc(uri, token)
                                        try {
                                            extractLinks(doc, doc.getPage(sel), targets)
                                        } catch (e: Exception) {
                                            emptyList()
                                        }
                                    }
                                    val added = ArrayList(targets.subList(before, targets.size))
                                    if (added.isNotEmpty()) main.post {
                                        if (token == loadToken) reflowTargets.addAll(added)
                                    }
                                }
                            }
                            if (i < 0) break
                            val tp0 = SystemClock.uptimeMillis()
                            val raw: String = try {
                                val md = myDoc
                                if (md != null) {
                                    val page = md.getPage(i)
                                    myStripper.pageLinks = links
                                    myStripper.extractPageText(md, i + 1, pageWidth(page))
                                } else {
                                    synchronized(docLock) {
                                        val doc = ensureDoc(uri, token)
                                        val page = doc.getPage(i)
                                        myStripper.pageLinks = links
                                        myStripper.extractPageText(doc, i + 1, pageWidth(page))
                                    }
                                }
                            } catch (t: Throwable) {
                                synchronized(claimLock) { finished[i] = false }
                                if (wid != 0) return@worker
                                throw t
                            }
                            val tpText = SystemClock.uptimeMillis() - tp0
                            sinceOpen++
                            sharedDone++
                            val res = Reflow.reflow(raw)
                            if (token != loadToken) return@worker
                            if (res.text.isNotBlank()) withTextA.incrementAndGet()
                            val imgPaths = try {
                                savePageImages(myStripper, i, res.text.length, imgDir, scanFigsNow)
                            } catch (t: Throwable) {
                                emptyList()
                            }
                            val pt = PageText(res.text, res.spans, true, if (imgPaths.isEmpty()) null else imgPaths.joinToString("\n"))
                            val d: Int
                            synchronized(claimLock) {
                                local[i] = pt
                                d = doneA.incrementAndGet()
                            }
                            val pi = i
                            main.post {
                                if (token != loadToken) return@post
                                if (pi < pages.size) {
                                    pages[pi] = pt
                                    notifyPage(pi)
                                }
                                status.text = if (d < total) "Carregando… $d de $total páginas"
                                else "$total páginas · refluxo"
                                val np = if (d >= total) -1 else base + ((100 - base) * d.toLong() / total).toInt()
                                if (d >= total || np > loadPct) loadPct = np
                                refreshLoadIndicator()
                                if (d >= total) resumeUi()
                                if (d == total) {
                                    pagesComplete = true
                                    pendingPage = -1
                                }
                            }
                            if (d == total) {
                                if (local.all { it != null }) {
                                    writeReflowCache(cacheFile, targets, local.map { it!! })
                                }
                                if (withTextA.get() == 0) {
                                    main.post {
                                        if (token != loadToken) return@post
                                        status.text =
                                            "Este PDF não tem texto (é só imagem). Use o modo Original ou faça o OCR."
                                    }
                                }
                            }
                        }
                    } finally {
                        try { myDoc?.close() } catch (_: Throwable) {}
                    }
                }
                if (done < total) {
                    Thread { try { runWorker(1) } catch (_: Throwable) {} }.start()
                    runWorker(0)
                }
            } catch (e: Exception) {
                main.post {
                    if (token != loadToken) return@post
                    status.text = "Não foi possível abrir o PDF."
                    loadPct = -1
                    refreshLoadIndicator()
                    Toast.makeText(this@MainActivity, "Não foi possível abrir o PDF.", Toast.LENGTH_LONG).show()
                    Toast.makeText(this, e.message ?: "Erro", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** EPUB: lê o livro inteiro de uma vez (é rápido) e mostra no mesmo Refluxo do PDF. */
    private fun showEpub(uri: Uri, token: Int) {
        if (pagesUri == uri && pagesComplete) {
            reflowAdapter.notifyDataSetChanged()
            status.text = "${pages.size} páginas · ${if (docIsComic) "quadrinhos" else if (docIsTxt) "TXT" else if (docIsDoc) "DOC" else if (docIsOdt) "ODT" else if (docIsDocx) "DOCX" else if (docKind.isNotEmpty()) docKind else "EPUB"}"
            loadPct = -1
            applyPendingFrac(pages.size)
            restorePending()
            pendingPage = -1
            updatePageIndicator()
            return
        }
        uiPaused = false
        pausedChanges.clear()
        focusLock = -1
        pages.clear()
        reflowTargets.clear()
        pagesUri = uri
        pagesComplete = false
        reflowAdapter.notifyDataSetChanged()
        status.text = "Abrindo…"
        Thread {
            try {
                // copia o EPUB para um arquivo: o zip precisa de acesso direto para ler as figuras
                setLoad(token, 0)
                val old = epubZip
                epubZip = null
                try { old?.close() } catch (_: Throwable) {}
                val f = File(cacheDir, "epub_${System.identityHashCode(this@MainActivity)}.epub")
                copyUri(uri, f, token, 0, 60)
                epubFile = f
                var zipSrc = f
                val book = if (docIsComic) {
                    val ld = ComicBook.load(f, File(cacheDir, "comic_${System.identityHashCode(this@MainActivity)}.cbz"))
                    zipSrc = ld.zip
                    ld.result
                } else if (docIsTxt) {
                    TxtBook.load(f)
                } else if (docIsDoc) {
                    val iz = File(cacheDir, "doc_img_${System.identityHashCode(this@MainActivity)}.zip")
                    try { iz.delete() } catch (_: Throwable) {}
                    // muitos ".doc" são na verdade RTF
                    val r = if (RtfBook.isRtf(f)) {
                        RtfBook.toEpub(f, iz)
                        EpubBook.load(iz)
                    } else DocBook.load(f, iz)
                    if (iz.exists() && iz.length() > 0) zipSrc = iz // figuras extraídas do .doc
                    r
                } else if (docIsOdt) OdtBook.load(f) else if (docIsDocx) DocxBook.load(f) else if (docKind.isNotEmpty()) {
                    val ep = File(cacheDir, "mobi_${System.identityHashCode(this@MainActivity)}.epub")
                    if (docKind == "RTF") RtfBook.toEpub(f, ep) else MobiBook.toEpub(f, ep)
                    zipSrc = ep // as figuras são lidas do EPUB convertido
                    EpubBook.load(ep)
                } else EpubBook.load(f)
                epubZip = try { java.util.zip.ZipFile(zipSrc) } catch (_: Throwable) { null } // .doc não é zip
                main.post {
                    if (token != loadToken) return@post
                    epubBmp.evictAll()
                    reflowTargets.addAll(book.targets)
                    for (p in book.pages) pages.add(PageText(p.text, p.spans, true, p.image, p.fmts))
                    reflowAdapter.notifyDataSetChanged()
                    status.text = "${pages.size} páginas · ${if (docIsComic) "quadrinhos" else if (docIsTxt) "TXT" else if (docIsDoc) "DOC" else if (docIsOdt) "ODT" else if (docIsDocx) "DOCX" else if (docKind.isNotEmpty()) docKind else "EPUB"}"
                    pagesComplete = true
                    loadPct = -1
                    applyPendingFrac(pages.size)
                    restorePending()
                    pendingPage = -1
                    updatePageIndicator()
                }
            } catch (e: Throwable) {
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                    status.text = "Não foi possível abrir o arquivo."
                    Toast.makeText(this@MainActivity, "Não foi possível abrir o arquivo: ${e.message ?: "erro"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------ cache do refluxo

    private fun reflowCacheFile(key: String): File {
        val dir = File(cacheDir, "reflow")
        dir.mkdirs()
        val name = java.security.MessageDigest.getInstance("SHA-1")
            .digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$name.bin")
    }

    private fun writeStr(o: java.io.DataOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        o.writeInt(b.size)
        o.write(b)
    }

    private fun readStr(i: java.io.DataInputStream): String {
        val b = ByteArray(i.readInt())
        i.readFully(b)
        return String(b, Charsets.UTF_8)
    }

    @Volatile private var figUri: Uri? = null
    private val figPrLock = Any()
    private var figPr: PdfRenderer? = null
    private var figPrFd: ParcelFileDescriptor? = null
    private var figPrUri: Uri? = null

    /** Desenha a página [i] (0-based) com o leitor nativo, ~1100 px de largura; null se não der. */
    private fun renderFigPage(i: Int, pageW: Float, pageH: Float): Bitmap? {
        val u = figUri ?: return null
        if (pageW <= 0f || pageH <= 0f) return null
        return try {
            synchronized(figPrLock) {
                if (figPr == null || figPrUri != u) {
                    try { figPr?.close() } catch (_: Throwable) {}
                    try { figPrFd?.close() } catch (_: Throwable) {}
                    figPr = null; figPrFd = null
                    val fd = contentResolver.openFileDescriptor(u, "r") ?: return null
                    figPrFd = fd
                    figPr = PdfRenderer(fd)
                    figPrUri = u
                }
                val pr = figPr ?: return null
                if (i < 0 || i >= pr.pageCount) return null
                val w = 1500
                val h = (w * pageH / pageW).toInt().coerceIn(200, 3000)
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                b.eraseColor(Color.WHITE)
                val pg = pr.openPage(i)
                try { pg.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) } finally { pg.close() }
                b
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * PDF escaneado com texto (OCR): acha trechos da página sem texto que têm "tinta" (provável figura) e recorta
     * esse trecho da imagem da página. Aproximado: figuras com texto de OCR por cima não são achadas.
     */
    private fun detectScannedFigures(st: LinkStripper, fi: FoundImage?, page: Int, dir: File): List<String> {
        val gl = st.pageGlyphs().filter { it.ch.isNotBlank() && it.size > 0f }
        val pageH = st.pageHeightPt
        val pageW = st.pageWidthPt
        if (pageH <= 0f || pageW <= 0f) return emptyList()
        // poucas letras (capa, página só com figura): vale se a página tem imagem; senão não é PDF escaneado
        if (gl.size < 20 && fi == null && st.doSeen.isEmpty()) return emptyList()
        // faixas verticais ocupadas por linhas de texto (em pontos)
        val sizes = gl.map { it.size }.sorted()
        val med = if (sizes.isEmpty()) 10f else sizes[sizes.size / 2]
        val iv = gl.map { floatArrayOf(it.y - 0.85f * it.size, it.y + 0.3f * it.size, 1f) }.sortedBy { it[0] }
        val bands = ArrayList<FloatArray>()
        for (a in iv) {
            val last = bands.lastOrNull()
            if (last != null && a[0] <= last[1] + 0.6f * med) {
                if (a[1] > last[1]) last[1] = a[1]
                last[2] += 1f
            } else {
                bands.add(floatArrayOf(a[0], a[1], 1f))
            }
        }
        // rótulo curto dentro da figura (ex.: "Lordose" ao lado de uma seta): não deve partir a figura em duas
        run {
            val minGap = maxOf(0.10f * pageH, 3.5f * med)
            var k = 0
            while (k < bands.size - 1) {
                val b = bands[k]
                val small = b[2] <= 14f && b[1] - b[0] <= 3.2f * med
                val gapAfter = bands[k + 1][0] - b[1]
                val gapBefore = if (k == 0) b[0] else b[0] - bands[k - 1][1]
                if (small && gapAfter >= minGap && gapBefore >= minGap) bands.removeAt(k) else k++
            }
        }
        // espaços sem texto: no meio da página a partir de 10% da altura; no topo/rodapé só se bem maiores (margem)
        val gaps = ArrayList<FloatArray>()
        if (bands.isEmpty()) {
            gaps.add(floatArrayOf(0f, pageH))
        } else {
            if (bands.first()[0] > 0.18f * pageH) gaps.add(floatArrayOf(0f, bands.first()[0]))
            for (k in 0 until bands.size - 1) {
                val g0 = bands[k][1]
                val g1 = bands[k + 1][0]
                if (g1 - g0 >= maxOf(0.10f * pageH, 3.5f * med)) gaps.add(floatArrayOf(g0, g1))
            }
            if (pageH - bands.last()[1] > 0.18f * pageH) gaps.add(floatArrayOf(bands.last()[1], pageH))
        }
        if (gaps.isEmpty()) return emptyList() // sem espaços sem texto: nem abre a imagem da página
        val w0 = fi?.img?.getWidth() ?: 0
        val h0 = fi?.img?.getHeight() ?: 0
        var sub = 1
        while (w0 > 0 && (w0 / sub).toLong() * (h0 / sub) > 2_000_000L) sub++
        // 1º: o leitor nativo desenha a página como ela aparece (recortes, imagens JPEG2000, camadas); 2º: decodifica a imagem
        val bmp: Bitmap = renderFigPage(page, pageW, pageH) ?: (try {
            if (fi == null) null else if (sub == 1) fi.img.getImage() else fi.img.getImage(null, sub)
        } catch (_: Throwable) {
            null
        }) ?: return emptyList()
        val out = ArrayList<String>()
        val oldPrio = try { android.os.Process.getThreadPriority(android.os.Process.myTid()) } catch (_: Throwable) { 0 }
        try { android.os.Process.setThreadPriority(4) } catch (_: Throwable) {} // não atrapalha os toques na tela
        try {
            val bw = bmp.width
            val bh = bmp.height
            val sy = bh / pageH
            var n = 0
            for (g in gaps) {
                if (n >= 4) break
                val py0 = (g[0] * sy).toInt().coerceIn(0, bh - 1) + (0.01f * bh).toInt()
                val py1 = (g[1] * sy).toInt().coerceIn(0, bh) - (0.01f * bh).toInt()
                val x0 = (0.03f * bw).toInt()
                val x1 = (0.97f * bw).toInt()
                if (py1 - py0 < 0.06f * bh) continue
                val step = 3
                val rows = (py1 - py0) / step
                val cols = (x1 - x0) / step
                if (rows < 8 || cols < 8) continue
                val lum = IntArray(rows * cols)
                for (ry in 0 until rows) for (cx in 0 until cols) {
                    val c = bmp.getPixel(x0 + cx * step, py0 + ry * step)
                    lum[ry * cols + cx] = (299 * Color.red(c) + 587 * Color.green(c) + 114 * Color.blue(c)) / 1000
                }
                val sorted = lum.sortedArray()
                val paper = sorted[(sorted.size * 0.8f).toInt().coerceAtMost(sorted.size - 1)]
                val thr = paper - 55
                val rowInk = IntArray(rows)
                val colInk = IntArray(cols)
                var total = 0
                for (ry in 0 until rows) for (cx in 0 until cols) {
                    if (lum[ry * cols + cx] < thr) {
                        rowInk[ry]++
                        colInk[cx]++
                        total++
                    }
                }
                if (total < 0.015f * rows * cols) continue // quase só papel em branco
                val rMin = maxOf(2, (0.01f * cols).toInt())
                val cMin = maxOf(2, (0.01f * rows).toInt())
                val ry0 = (0 until rows).firstOrNull { rowInk[it] >= rMin } ?: continue
                val ry1 = (rows - 1 downTo 0).firstOrNull { rowInk[it] >= rMin } ?: continue
                val cx0 = (0 until cols).firstOrNull { colInk[it] >= cMin } ?: continue
                val cx1 = (cols - 1 downTo 0).firstOrNull { colInk[it] >= cMin } ?: continue
                val padX = (0.015f * bw).toInt()
                val padY = (0.015f * bh).toInt()
                val fx0 = (x0 + cx0 * step - padX).coerceAtLeast(0)
                val fx1 = (x0 + cx1 * step + padX).coerceAtMost(bw)
                val fy0 = (py0 + ry0 * step - padY).coerceAtLeast(0)
                val fy1 = (py0 + ry1 * step + padY).coerceAtMost(bh)
                if (fx1 - fx0 < 0.12f * bw || fy1 - fy0 < 0.06f * bh) continue
                val f = File(dir, "p%05d_s%d.jpg".format(page, n))
                try {
                    dir.mkdirs()
                    val crop = Bitmap.createBitmap(bmp, fx0, fy0, fx1 - fx0, fy1 - fy0)
                    java.io.FileOutputStream(f).use { crop.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    crop.recycle()
                    out.add(f.path)
                    n++
                } catch (t: Throwable) {
                    try { f.delete() } catch (_: Throwable) {}
                }
            }
            // capa / página quase só de imagem (fundo escuro ou colorido, com o título sobre a foto): a página inteira é a figura
            if (gl.size <= 60) {
                var dark = 0
                var tot = 0
                var yy = 0
                while (yy < bh) {
                    var xx = 0
                    while (xx < bw) {
                        val c = bmp.getPixel(xx, yy)
                        if ((299 * Color.red(c) + 587 * Color.green(c) + 114 * Color.blue(c)) / 1000 < 200) dark++
                        tot++
                        xx += 8
                    }
                    yy += 8
                }
                if (tot > 0 && dark > 0.35f * tot) {
                    out.clear()
                    val f = File(dir, "p%05d_s0.jpg".format(page))
                    try {
                        dir.mkdirs()
                        java.io.FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                        out.add(f.path)
                    } catch (t: Throwable) {
                        try { f.delete() } catch (_: Throwable) {}
                    }
                }
            }
        } finally {
            bmp.recycle()
            try { android.os.Process.setThreadPriority(oldPrio) } catch (_: Throwable) {}
        }
        return out
    }

    /** Salva em arquivos as figuras da página recém-lida (maiores que ~50 pt); devolve os caminhos, de cima para baixo. */
    private fun savePageImages(st: LinkStripper, page: Int, textLen: Int, dir: File, scan: Boolean = false): List<String> {
        val nDo = st.doSeen.size
        if (page < 5 || st.foundImages.isNotEmpty() || nDo > 0) {
        }
        val area = st.pageAreaPt
        // PDF escaneado com OCR (a página é uma imagem, às vezes JPEG2000 dentro de Form, recortada): a página é desenhada
        // pelo leitor nativo e as figuras são achadas nos espaços sem texto, mesmo em páginas com pouco texto
        if (scan) {
            val full0 = st.foundImages.filter { area > 0f && it.wPt * it.hPt > 0.6f * area }
                .maxByOrNull { it.wPt * it.hPt }
            val enough = st.pageGlyphs().size >= 20 || full0 != null || st.doSeen.isNotEmpty()
            if (enough && (full0 != null || st.foundImages.isEmpty())) {
                val r = try { detectScannedFigures(st, full0, page, dir) } catch (_: Throwable) { emptyList() }
                if (r.isNotEmpty() || textLen > 200) return r
            }
        }
        if (st.foundImages.isEmpty()) return emptyList()
        val cands = st.foundImages
            .filter { it.wPt >= 50f && it.hPt >= 50f }
            .filter { it.img.getWidth() >= 80 && it.img.getHeight() >= 80 }
            // imagem do tamanho da página com muito texto: é o fundo de um PDF escaneado com OCR, não uma figura
            .filter { !(area > 0f && it.wPt * it.hPt > 0.85f * area && textLen > 200) }
            .sortedByDescending { it.y + it.hPt }
            .distinctBy { Triple(it.img.getWidth(), it.img.getHeight(), (it.y / 5f).toInt()) }
            .take(6)
        if (cands.isEmpty()) {
            // PDF escaneado com OCR: a página inteira é uma imagem; procura figuras pelos espaços sem texto
            val full = st.foundImages.filter { area > 0f && it.wPt * it.hPt > 0.6f * area }
                .maxByOrNull { it.wPt * it.hPt }
            if (scan && full != null && textLen > 200) return detectScannedFigures(st, full, page, dir)
            return emptyList()
        }
        dir.mkdirs()
        val out = ArrayList<String>()
        for ((k, fi) in cands.withIndex()) {
            val f = File(dir, "p%05d_%d.jpg".format(page, k))
            if (!f.exists() || f.length() == 0L) {
                try {
                    // JPEG comum (RGB/cinza, sem máscara): copia os bytes originais, sem decodificar nem recomprimir
                    val raw: ByteArray? = try {
                        val cs = fi.img.getColorSpace()?.getName()
                        if (fi.img.getSuffix() == "jpg" && !fi.img.isStencil() && fi.img.getSoftMask() == null &&
                            fi.img.getMask() == null && (cs == "DeviceRGB" || cs == "DeviceGray")
                        ) fi.img.createInputStream(listOf("DCTDecode")).use { it.readBytes() } else null
                    } catch (_: Throwable) {
                        null
                    }
                    if (raw != null && raw.size > 200) {
                        f.writeBytes(raw)
                        val ob = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeFile(f.path, ob)
                        if (ob.outWidth > 0 && ob.outHeight > 0) {
                            out.add(f.path)
                            continue
                        }
                        f.delete() // não abre: segue pelo caminho normal
                    }
                    val w = fi.img.getWidth()
                    val h = fi.img.getHeight()
                    var sub = 1
                    while ((w / sub).toLong() * (h / sub) > 6_000_000L) sub++
                    var bmp: Bitmap? = try {
                        if (sub == 1) fi.img.getImage() else fi.img.getImage(null, sub)
                    } catch (_: Throwable) {
                        null
                    }
                    if (bmp == null) continue
                    if (bmp.hasAlpha()) {
                        val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                        val c = android.graphics.Canvas(flat)
                        c.drawColor(Color.WHITE)
                        c.drawBitmap(bmp, 0f, 0f, null)
                        bmp.recycle()
                        bmp = flat
                    }
                    val finalBmp: Bitmap = bmp
                    java.io.FileOutputStream(f).use { finalBmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    finalBmp.recycle()
                } catch (t: Throwable) {
                    try { f.delete() } catch (_: Throwable) {}
                    continue
                }
            }
            out.add(f.path)
        }
        return out
    }

    private fun writeReflowCache(f: File, targets: List<LinkTarget>, pgs: List<PageText>) {
        try {
            val tmp = File(f.parentFile, f.name + ".tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmp))).use { o ->
                o.writeInt(REFLOW_CACHE_VERSION)
                o.writeInt(targets.size)
                for (t in targets) {
                    o.writeInt(t.page)
                    val u = t.uri
                    o.writeBoolean(u != null)
                    if (u != null) writeStr(o, u)
                }
                o.writeInt(pgs.size)
                for (p in pgs) {
                    writeStr(o, p.text)
                    o.writeInt(p.spans.size)
                    for (sp in p.spans) {
                        o.writeInt(sp.start)
                        o.writeInt(sp.end)
                        o.writeInt(sp.id)
                    }
                    val imgs = if (p.image != null) p.image.split('\n') else emptyList()
                    o.writeInt(imgs.size)
                    for (im in imgs) writeStr(o, im)
                }
            }
            f.delete()
            tmp.renameTo(f)
            // mantém só os 25 arquivos mais recentes
            f.parentFile?.listFiles { x -> x.name.endsWith(".bin") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(25)
                ?.forEach { it.delete() }
            // figuras guardadas de PDFs cujo texto já saiu do cache (só as com mais de 6 h, para não mexer nas em andamento)
            f.parentFile?.listFiles { x -> x.isDirectory && x.name.startsWith("img_") }?.forEach { d ->
                if (!File(d.parentFile, d.name.removePrefix("img_") + ".bin").exists() &&
                    System.currentTimeMillis() - d.lastModified() > 6L * 3600_000L
                ) d.deleteRecursively()
            }
        } catch (_: Throwable) {
        }
    }

    private fun readReflowCache(f: File): ReflowData? {
        if (!f.exists()) return null
        return try {
            java.io.DataInputStream(java.io.BufferedInputStream(java.io.FileInputStream(f))).use { i ->
                if (i.readInt() != REFLOW_CACHE_VERSION) return@use null
                val nt = i.readInt()
                val targets = ArrayList<LinkTarget>(nt)
                for (k in 0 until nt) {
                    val page = i.readInt()
                    val uri = if (i.readBoolean()) readStr(i) else null
                    targets.add(LinkTarget(page, uri))
                }
                val np = i.readInt()
                val pgs = ArrayList<PageText>(np)
                for (k in 0 until np) {
                    val text = readStr(i)
                    val ns = i.readInt()
                    val spans = ArrayList<Reflow.Span>(ns)
                    for (m in 0 until ns) {
                        val st = i.readInt()
                        val en = i.readInt()
                        val id = i.readInt()
                        spans.add(Reflow.Span(st, en, id))
                    }
                    val ni = i.readInt()
                    val imgs = ArrayList<String>(ni)
                    for (m2 in 0 until ni) imgs.add(readStr(i))
                    pgs.add(PageText(text, spans, true, if (imgs.isEmpty()) null else imgs.joinToString("\n")))
                }
                ReflowData(targets, pgs)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun showOriginal(uri: Uri, token: Int) {
        sizes.clear()
        imageAdapter.notifyDataSetChanged()
        infoRequested.clear()
        status.text = "Abrindo…"
        // medição interrompida numa saída anterior do modo Original: continua de onde parou
        val snapSame = scanUri == uri
        val snapArr: List<IntArray> = if (snapSame) ArrayList(scanArr) else emptyList()
        val snapNext = if (snapSame) scanNext else 1

        Thread {
            android.os.Process.setThreadPriority(9) // a tela tem prioridade sobre a medição das páginas
            var fd: ParcelFileDescriptor? = null
            var pr: PdfRenderer? = null
            try {
                val to0 = SystemClock.uptimeMillis()
                val f = contentResolver.openFileDescriptor(uri, "r")!!
                fd = f
                val r = PdfRenderer(f)
                pr = r
                val count = r.pageCount
                if (count == 0) throw IllegalStateException("PDF sem páginas")

                val cachedSizes = if (origScanUri == uri) origScanSizes else null
                if (cachedSizes != null && cachedSizes.size == count) {
                    // este PDF já foi todo medido numa abertura anterior: abre direto, sem novo carregamento
                    main.post {
                        if (token != loadToken) {
                            synchronized(rendererLock) {
                                try { r.close() } catch (_: Throwable) {}
                            }
                            try { f.close() } catch (_: Throwable) {}
                            return@post
                        }
                        synchronized(rendererLock) {
                            renderer = r
                            renderFd = f
                        }
                        sizes.addAll(cachedSizes)
                        sizesUri = uri
                        imageAdapter.notifyDataSetChanged()
                        status.text = "$count páginas · original"
                        loadPct = -1
                        restorePending()
                        pendingPage = -1
                        updatePageIndicator()
                    }
                    return@Thread
                }

                // só a primeira página é medida agora: as demais começam com o mesmo tamanho
                // e são corrigidas em segundo plano (assim a leitura começa na hora)
                val resumeOk = snapArr.size == count && snapNext > 1
                val first: IntArray
                if (resumeOk) first = snapArr[0] else {
                    val p0 = r.openPage(0)
                    first = intArrayOf(p0.width, p0.height)
                    p0.close()
                }
                val startAt = if (resumeOk) snapNext else 1

                main.post {
                    if (token != loadToken) {
                        synchronized(rendererLock) {
                            try { r.close() } catch (_: Throwable) {}
                        }
                        try { f.close() } catch (_: Throwable) {}
                        return@post
                    }
                    synchronized(rendererLock) {
                        renderer = r
                        renderFd = f
                    }
                    if (resumeOk) sizes.addAll(snapArr) else for (i in 0 until count) sizes.add(first)
                    if (!resumeOk) {
                        scanUri = uri
                        scanArr = ArrayList(sizes)
                        scanNext = 1
                    }
                    sizesUri = uri
                    imageAdapter.notifyDataSetChanged()
                    status.text = "$count páginas · original"
                    loadPct = if (count > 1) maxOf(1, (100L * (startAt - 1) / (count - 1)).toInt()) else -1
                    restorePending()
                    pendingPage = -1
                    updatePageIndicator()
                }

                // a medição usa um leitor próprio: assim não disputa a trava com o desenho das páginas
                var fd2: ParcelFileDescriptor? = null
                var r2: PdfRenderer? = null
                try {
                    fd2 = contentResolver.openFileDescriptor(uri, "r")
                    r2 = PdfRenderer(fd2!!)
                } catch (_: Throwable) {
                    try { r2?.close() } catch (_: Throwable) {}
                    try { fd2?.close() } catch (_: Throwable) {}
                    r2 = null
                    fd2 = null
                }
                try {
                    var diffs = ArrayList<IntArray>()
                    for (i in startAt until count) {
                        if (token != loadToken) return@Thread
                        var w = 0
                        var h = 0
                        var ok = false
                        val sr = r2
                        if (sr != null) {
                            try {
                                val p = sr.openPage(i)
                                try { w = p.width; h = p.height } finally { p.close() }
                                ok = true
                            } catch (_: Throwable) {}
                        }
                        if (!ok) {
                            try {
                                synchronized(rendererLock) {
                                    val p = r.openPage(i)
                                    try { w = p.width; h = p.height } finally { p.close() }
                                }
                                ok = true
                            } catch (_: Throwable) {}
                        }
                        // página que não abre (defeito no PDF): segue com o tamanho da primeira, sem parar a medição
                        if (!ok) { w = first[0]; h = first[1] }
                        if (w != first[0] || h != first[1]) diffs.add(intArrayOf(i, w, h))
                        if (i % 20 == 0 || i == count - 1) setLoad(token, (100L * i / (count - 1)).toInt())
                        if (i % 20 == 0 || i == count - 1) {
                            val batch = diffs
                            diffs = ArrayList()
                            val nextI = i + 1
                            main.post {
                                if (token != loadToken) return@post
                                for (d in batch) {
                                    if (d[0] < sizes.size) {
                                        sizes[d[0]] = intArrayOf(d[1], d[2])
                                        if (d[0] < scanArr.size) scanArr[d[0]] = sizes[d[0]]
                                        imageAdapter.notifyItemChanged(d[0])
                                    }
                                }
                                scanNext = nextI
                                // chegaram tamanhos novos: no zoom < 1 a referência (maior página) pode ter mudado
                                if (zoom < 1f && !docIsComic && batch.isNotEmpty()) {
                                    var mw = 1
                                    var mh = 1
                                    for (q in sizes) {
                                        if (q[0] > mw) mw = q[0]
                                        if (q[1] > mh) mh = q[1]
                                    }
                                    if (mw != refUsedW || mh != refUsedH) imageAdapter.notifyDataSetChanged()
                                }
                            }
                        }
                    }
                    main.post {
                        if (token != loadToken) return@post
                        origScanUri = uri
                        origScanSizes = ArrayList(sizes)
                        loadPct = -1
                        refreshLoadIndicator()
                    }
                } catch (_: Throwable) {
                    // medição interrompida: nunca deixa o contador de carregamento parado
                    main.post {
                        if (token != loadToken) return@post
                        loadPct = -1
                        refreshLoadIndicator()
                    }
                } finally {
                    try { r2?.close() } catch (_: Throwable) {}
                    try { fd2?.close() } catch (_: Throwable) {}
                }
            } catch (e: Throwable) {
                try { pr?.close() } catch (_: Throwable) {}
                try { fd?.close() } catch (_: Throwable) {}
                main.post {
                    if (token != loadToken) return@post
                    status.text = "Não foi possível abrir o PDF no modo Original."
                    loadPct = -1
                    refreshLoadIndicator()
                    Toast.makeText(this@MainActivity, "Não foi possível abrir o PDF no modo Original.", Toast.LENGTH_LONG).show()
                    Toast.makeText(this, e.message ?: "Erro", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /**
     * CBZ/CBR/CB7 (zip, RAR e 7z): lê o arquivo escolhido direto pelo descritor, sem copiar, e extrai uma imagem por vez
     * para o cache; cada página aparece assim que é extraída. Devolve false (sem ter mostrado nada) se não for
     * possível; aí o chamador usa o caminho antigo (cópia + conversão para zip).
     */
    private fun comicStream(uri: Uri, token: Int): Boolean {
        val pfd = try { contentResolver.openFileDescriptor(uri, "r") } catch (_: Throwable) { null } ?: return false
        var shown = 0
        val dir = File(cacheDir, "comic_pages_${System.identityHashCode(this@MainActivity)}")
        val names = ArrayList<String>()
        val used = HashSet<String>()
        var srcLen = 1L
        val tStart = SystemClock.uptimeMillis()

        // mostra uma página recém-extraída (arquivo `out`) e atualiza o contador
        fun emit(name: String, out: File, pct: Int) {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try { android.graphics.BitmapFactory.decodeFile(out.path, o) } catch (_: Throwable) {}
            val dims = if (o.outWidth > 0 && o.outHeight > 0) intArrayOf(o.outWidth, o.outHeight) else intArrayOf(1000, 1500)
            names.add(name)
            val first = shown == 0
            shown++
            val count = shown
            main.post {
                if (token != loadToken) return@post
                comicFiles.add(out)
                sizes.add(dims)
                imageAdapter.notifyItemInserted(sizes.size - 1)
                status.text = "$count páginas · quadrinhos"
                if (first) {
                    restorePending()
                    pendingPage = -1
                    updatePageIndicator()
                }
            }
            setLoad(token, pct)
        }

        // fim: se o arquivo não estava em ordem natural, reordena as páginas; esconde o contador
        fun finishPages() {
            val order = names.indices.sortedWith { a, b -> ComicBook.natural.compare(names[a], names[b]) }
            val sorted = order.withIndex().all { it.index == it.value }
            main.post {
                if (token != loadToken) return@post
                if (!sorted && comicFiles.size == order.size) {
                    val nf = ArrayList<File>(order.size)
                    val ns = ArrayList<IntArray>(order.size)
                    for (i in order) { nf.add(comicFiles[i]); ns.add(sizes[i]) }
                    comicFiles = nf
                    sizes.clear()
                    sizes.addAll(ns)
                    bmpCache.evictAll()
                    imageAdapter.notifyDataSetChanged()
                }
                loadPct = -1
                refreshLoadIndicator()
            }
        }

        val arcs = me.zhanghai.android.libarchive.Archive.readNew()
        var is7z = false
        try {
            val h = ByteArray(8)
            val got = try { android.system.Os.pread(pfd.fileDescriptor, h, 0, 8, 0L) } catch (_: Throwable) { -1 }
            val isRar = got >= 3 && h[0] == 0x52.toByte() && h[1] == 0x61.toByte() && h[2] == 0x72.toByte()
            is7z = got >= 3 && h[0] == 0x37.toByte() && h[1] == 0x7A.toByte() && h[2] == 0xBC.toByte()
            val isZip = got >= 2 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte()
            if (!isRar && !is7z && !isZip) return false
            dir.mkdirs()
            dir.listFiles()?.forEach { try { it.delete() } catch (_: Throwable) {} }
            me.zhanghai.android.libarchive.Archive.readSupportFilterAll(arcs)
            me.zhanghai.android.libarchive.Archive.readSupportFormatAll(arcs)
            me.zhanghai.android.libarchive.Archive.readOpenFd(arcs, pfd.fd, 65536)
            srcLen = pfd.statSize.coerceAtLeast(1L)
            val buf = java.nio.ByteBuffer.allocateDirect(65536)
            val tmp = ByteArray(65536)
            var written = 0L
            var skipped = 0L // tamanho das entradas que não são imagem: também contam no progresso
            var e = me.zhanghai.android.libarchive.Archive.readNextHeader(arcs)
            while (e != 0L) {
                if (token != loadToken) return true
                val name: String = (me.zhanghai.android.libarchive.ArchiveEntry.pathnameUtf8(e) ?: "").replace('\\', '/')
                val size = me.zhanghai.android.libarchive.ArchiveEntry.stat(e).stSize
                if (size > 0 && ComicBook.isImage(name) && used.add(name)) {
                    val ext = name.substringAfterLast('.', "jpg").lowercase().filter { it.isLetterOrDigit() }.ifEmpty { "jpg" }
                    val out = File(dir, "%05d.%s".format(names.size, ext))
                    var total = 0L
                    java.io.FileOutputStream(out).buffered(65536).use { os ->
                        while (total < size) {
                            buf.clear()
                            me.zhanghai.android.libarchive.Archive.readData(arcs, buf)
                            val n = if (buf.position() > 0) buf.position()
                            else if (buf.limit() < buf.capacity()) buf.limit() else 0
                            if (n <= 0) break
                            buf.flip().let { if (it.limit() == 0) { buf.limit(n); buf.position(0) } }
                            buf.get(tmp, 0, n)
                            os.write(tmp, 0, n)
                            total += n
                            written += n
                        }
                    }
                    emit(name, out, (99L * (written + skipped) / srcLen).toInt().coerceAtMost(99))
                } else if (size > 0) {
                    skipped += size
                    setLoad(token, (99L * (written + skipped) / srcLen).toInt().coerceAtMost(99))
                }
                e = me.zhanghai.android.libarchive.Archive.readNextHeader(arcs)
            }
            if (shown == 0) return false
            finishPages()
            return true
        } catch (t: Throwable) {
            if (shown > 0) {
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                }
                return true
            }
            if (!is7z) return false
            // 7z que a primeira biblioteca recusou: segunda biblioteca (commons-compress), também aos poucos
            try {
                names.clear()
                used.clear()
                dir.mkdirs()
                dir.listFiles()?.forEach { try { it.delete() } catch (_: Throwable) {} }
                val fis = java.io.FileInputStream(pfd.fileDescriptor)
                fis.channel.position(0L) // a primeira biblioteca já avançou o arquivo: volta ao início
                var done = 0L
                val b2 = ByteArray(65536)
                org.apache.commons.compress.archivers.sevenz.SevenZFile(fis.channel).use { sz ->
                    var en = sz.nextEntry
                    while (en != null) {
                        if (token != loadToken) return true
                        if (!en.isDirectory && en.hasStream()) {
                            val name = (en.name ?: "").replace('\\', '/')
                            if (ComicBook.isImage(name) && used.add(name)) {
                                val ext = name.substringAfterLast('.', "jpg").lowercase().filter { it.isLetterOrDigit() }.ifEmpty { "jpg" }
                                val out = File(dir, "%05d.%s".format(names.size, ext))
                                var left = en.size
                                java.io.FileOutputStream(out).buffered(65536).use { os ->
                                    while (left > 0) {
                                        val r = sz.read(b2, 0, minOf(b2.size.toLong(), left).toInt())
                                        if (r < 0) break
                                        os.write(b2, 0, r)
                                        left -= r
                                        done += r
                                    }
                                }
                                emit(name, out, (99L * done / srcLen).toInt().coerceAtMost(99))
                            } else {
                                done += en.size.coerceAtLeast(0L)
                            }
                        }
                        en = sz.nextEntry
                    }
                }
                if (shown == 0) return false
                finishPages()
                return true
            } catch (t2: Throwable) {
                if (shown == 0) return false
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                }
                return true
            }
        } finally {
            try { me.zhanghai.android.libarchive.Archive.readClose(arcs) } catch (_: Throwable) {}
            try { me.zhanghai.android.libarchive.Archive.free(arcs) } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
        }
    }

    /** CBZ/CBR: abre as imagens como páginas do visualizador do modo Original (zoom, pinça e arrasto iguais). */
    private fun showComic(uri: Uri, token: Int) {
        if (docIsImage) {
            showImages(uri, token)
            return
        }
        comicFiles = ArrayList()
        comicNames = emptyList()
        sizes.clear()
        imageAdapter.notifyDataSetChanged()
        infoRequested.clear()
        status.text = "Abrindo…"
        Thread {
            android.os.Process.setThreadPriority(9)
            try {
                setLoad(token, 0)
                val old = epubZip
                epubZip = null
                try { old?.close() } catch (_: Throwable) {}
                // apresentações também são zips, mas precisam ser desenhadas antes
                val slides = slideKind.isNotEmpty()
                if (!slides && comicStream(uri, token)) return@Thread
                val f = File(cacheDir, "comic_src_${System.identityHashCode(this@MainActivity)}")
                val work = File(cacheDir, "comic_${System.identityHashCode(this@MainActivity)}.cbz")
                val prog: (Int) -> Unit = { p -> setLoad(token, 35 + 35 * p / 100) }
                // CBZ (zip): abre direto do arquivo escolhido, sem copiar (abre na hora, mesmo sendo grande)
                val tc0 = SystemClock.uptimeMillis()
                var pfd: ParcelFileDescriptor? = null
                var ld: ComicBook.Loaded? = null
                try {
                    val p = if (slides) null else contentResolver.openFileDescriptor(uri, "r")
                    pfd = p
                    if (p != null) {
                        val direct = File("/proc/self/fd/${p.fd}")
                        val h = ByteArray(2)
                        val got = java.io.FileInputStream(direct).use { it.read(h) }
                        if (got == 2 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte()) {
                            ld = ComicBook.load(direct, work, prog)
                            // o zip é reaberto por este caminho logo abaixo: o descritor fica aberto até lá
                        }
                    }
                } catch (e: Throwable) {
                    ld = null
                }
                if (ld == null) {
                    try { pfd?.close() } catch (_: Throwable) {}
                    pfd = null
                    val tcp = SystemClock.uptimeMillis()
                    copyUri(uri, f, token, 0, 35)
                    epubFile = f
                    val tl = SystemClock.uptimeMillis()
                    ld = if (slides) {
                        val drawn = File(cacheDir, "slides_${System.identityHashCode(this@MainActivity)}.zip")
                        SlidesBook.toZip(f, drawn, prog)
                        ComicBook.load(drawn, work)
                    } else ComicBook.load(f, work, prog)
                }
                val ldr: ComicBook.Loaded = ld!!
                setLoad(token, 70)
                val z = java.util.zip.ZipFile(ldr.zip, ldr.charset)
                try { pfd?.close() } catch (_: Throwable) {}
                val names = ldr.result.pages.map { it.image ?: "" }
                fun measure(n: String): IntArray {
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    try {
                        val e = z.getEntry(n)
                        if (e != null) z.getInputStream(e).use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
                    } catch (_: Throwable) {
                    }
                    return if (o.outWidth > 0 && o.outHeight > 0) intArrayOf(o.outWidth, o.outHeight) else intArrayOf(1000, 1500)
                }
                // só a primeira imagem é medida agora: as páginas aparecem na hora e o resto é corrigido em segundo plano
                val first = if (names.isNotEmpty()) measure(names[0]) else intArrayOf(1000, 1500)
                main.post {
                    if (token != loadToken) {
                        try { z.close() } catch (_: Throwable) {}
                        return@post
                    }
                    epubZip = z
                    comicNames = names
                    for (k in names.indices) sizes.add(first)
                    imageAdapter.notifyDataSetChanged()
                    status.text = "${names.size} ${if (slides) "slides" else "páginas · quadrinhos"}"
                    loadPct = if (names.size > 1) 70 else -1
                    refreshLoadIndicator()
                    restorePending()
                    pendingPage = -1
                    updatePageIndicator()
                }
                var diffs = ArrayList<IntArray>()
                for (i in 1 until names.size) {
                    if (token != loadToken) return@Thread
                    val d = measure(names[i])
                    if (d[0] != first[0] || d[1] != first[1]) diffs.add(intArrayOf(i, d[0], d[1]))
                    if (i % 10 == 0 || i == names.size - 1) {
                        setLoad(token, 70 + (30L * i / (names.size - 1)).toInt())
                        val batch = diffs
                        diffs = ArrayList()
                        main.post {
                            if (token != loadToken) return@post
                            for (x in batch) {
                                if (x[0] < sizes.size) {
                                    sizes[x[0]] = intArrayOf(x[1], x[2])
                                    imageAdapter.notifyItemChanged(x[0])
                                }
                            }
                        }
                    }
                }
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                }
            } catch (e: Throwable) {
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                    status.text = "Não foi possível abrir o arquivo."
                    Toast.makeText(this@MainActivity, "Não foi possível abrir o arquivo: ${e.message ?: "erro"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------ documento compartilhado

    /**
     * Chame com [docLock]. Copia o PDF para o cache (leitura por arquivo é bem mais rápida
     * que ler tudo para a memória) e abre o documento uma única vez para texto, links e seleção.
     */
    private fun ensureDoc(uri: Uri, token: Int = -1): PDDocument {
        val d = sharedDoc
        if (d != null && sharedDocUri == uri) return d
        try { sharedDoc?.close() } catch (_: Throwable) {}
        try { docFis?.close() } catch (_: Throwable) {}
        docFis = null
        docChannel = null
        try { docPfd?.close() } catch (_: Throwable) {}
        docPfd = null
        docFile = null
        sharedDoc = null
        sharedDocUri = null
        // primeiro tenta abrir direto do arquivo escolhido (sem copiar: abre na hora mesmo sendo grande)
        val t0 = SystemClock.uptimeMillis()
        var doc: PDDocument? = null
        try {
            val p = contentResolver.openFileDescriptor(uri, "r")
            if (p != null) {
                try {
                    val fis = java.io.FileInputStream(p.fileDescriptor)
                    val ch = fis.channel
                    val len = ch.size()
                    val hb = java.nio.ByteBuffer.allocate(5)
                    ch.read(hb, 0L)
                    if (len > 0 && String(hb.array(), Charsets.ISO_8859_1) == "%PDF-") {
                        val parser = com.tom_roush.pdfbox.pdfparser.PDFParser(FdAccess(ch, len))
                        parser.parse()
                        doc = parser.getPDDocument()
                        docFis = fis
                        docChannel = ch
                        docChLen = len
                        docPfd = p
                        docFile = null
                    } else {
                        p.close()
                    }
                } catch (e: Throwable) {
                    try { doc?.close() } catch (_: Throwable) {}
                    doc = null
                    docFis = null
                    docChannel = null
                    try { p.close() } catch (_: Throwable) {}
                }
            }
        } catch (e: Throwable) {
        }
        if (doc == null) {
            val f = File(cacheDir, "atual.pdf")
            if (token >= 0) copyUri(uri, f, token, 0, 30)
            else contentResolver.openInputStream(uri)!!.use { input ->
                f.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
            }
            doc = PDDocument.load(f)
            docFile = f
        }
        sharedDoc = doc
        sharedDocUri = uri
        return doc
    }

    /** Lê os links de uma página do modo original, só quando ela aparece. */
    private fun requestLinks(pos: Int) {
        if (docIsComic) return
        if (pageInfo.containsKey(pos) || !infoRequested.add(pos)) return
        val uri = currentUri ?: return
        val token = loadToken
        textExec.execute {
            val info = try {
                synchronized(docLock) {
                    val d = ensureDoc(uri)
                    val t = ArrayList<LinkTarget>()
                    val l = extractLinks(d, d.getPage(pos), t)
                    PageInfo(l, t)
                }
            } catch (_: Throwable) {
                null
            }
            main.post {
                if (token == loadToken) pageInfo[pos] = info ?: PageInfo(emptyList(), emptyList())
            }
        }
    }

    // ------------------------------------------------------------------ ir para a página

    private fun showGoToDialog() {
        val n = list.adapter?.itemCount ?: 0
        if (n == 0) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 a $n"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (docIsImage) "Ir para o arquivo" else "Ir para a página")
            .setMessage("Digite o número ${if (docIsImage) "do arquivo" else "da página"} (1 a $n)")
            .setView(box)
            .setPositiveButton("OK") { _, _ -> goToTyped(input.text.toString(), n) }
            .setNegativeButton("Cancelar", null)
            .create()
        input.setOnEditorActionListener { _, _, _ ->
            dlg.dismiss()
            goToTyped(input.text.toString(), n)
            true
        }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    private fun goToTyped(text: String, n: Int) {
        val p = text.trim().toIntOrNull()
        if (p == null || p < 1 || p > n) {
            Toast.makeText(this, "Digite um número de 1 a $n.", Toast.LENGTH_SHORT).show()
            return
        }
        goToPage(p - 1)
    }

    // ------------------------------------------------------------------ busca

    /** Sem acentos e em minúsculas, para a busca ignorar maiúsculas e acentos. */
    private fun fold(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
            .replace(markRegex, "").lowercase()

    /** A ocorrência em [at] não está dentro de uma palavra maior (antes e depois não há letra/dígito). */
    private fun isWholeAt(text: String, at: Int, len: Int): Boolean {
        val before = if (at > 0) text[at - 1] else ' '
        val after = if (at + len < text.length) text[at + len] else ' '
        return !before.isLetterOrDigit() && !after.isLetterOrDigit()
    }

    /** Só minúsculas (mantém os acentos), com a forma composta dos caracteres. */
    private fun exact(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC).lowercase()

    private fun showSearchDialog() {
        if (currentUri == null) {
            Toast.makeText(this, "Abra um arquivo primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            setSingleLine()
            hint = "Palavra ou frase"
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(lastQuery)
            setSelection(text.length)
        }
        val accentBox = CheckBox(this).apply {
            text = "Diferenciar acentos (ação ≠ acao)"
            isChecked = lastAccents
        }
        val wholeBox = CheckBox(this).apply {
            text = "Palavra inteira (ação ≠ organização)"
            isChecked = lastWhole
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
            addView(accentBox)
            addView(wholeBox)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Buscar no documento")
            .setView(box)
            .setPositiveButton("Buscar") { _, _ ->
                runSearch(input.text.toString(), accentBox.isChecked, wholeBox.isChecked)
            }
            .setNegativeButton("Fechar", null)
            .create()
        input.setOnEditorActionListener { _, _, _ ->
            dlg.dismiss()
            runSearch(input.text.toString(), accentBox.isChecked, wholeBox.isChecked)
            true
        }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    /** Procura em todas as páginas (o texto de cada página fica em cache para as próximas buscas). */
    private fun runSearch(q: String, accents: Boolean, whole: Boolean) {
        val uri = currentUri ?: return
        val query = q.trim().replace(wsRegex, " ")
        if (query.isEmpty()) return
        resultsDlg?.dismiss()
        lastQuery = query
        lastAccents = accents
        lastWhole = whole
        val fq = if (accents) exact(query) else fold(query)
        if (searchDocUri != uri) {
            pageTexts.clear()
            pageFolded.clear()
            searchDocUri = uri
        }
        val my = ++searchToken
        // EPUB: o texto já está na memória (só as páginas já carregadas, que no EPUB são todas)
        val epubTexts: List<String>? =
            if (docIsEpub || docIsDocx) pages.map { it.text.replace(wsRegex, " ").trim() } else null
        val snapshot = ArrayList(pageTexts)
        val snapshotF = ArrayList(pageFolded)
        val dlg = AlertDialog.Builder(this)
            .setTitle("Buscando “$query”")
            .setMessage("Preparando…")
            .setNegativeButton("Cancelar") { _, _ -> searchToken++ }
            .setCancelable(false)
            .create()
        dlg.show()

        Thread {
            try {
                val stripper = PDFTextStripper()
                val total = epubTexts?.size ?: synchronized(docLock) { ensureDoc(uri).numberOfPages }
                val hits = ArrayList<SearchHit>()
                var batchStart = snapshot.size
                val bt = ArrayList<String>()
                val bf = ArrayList<String>()

                fun flush() {
                    if (bt.isEmpty()) return
                    val start = batchStart
                    val ct = ArrayList(bt)
                    val cf = ArrayList(bf)
                    batchStart += bt.size
                    bt.clear()
                    bf.clear()
                    main.post {
                        if (pageTexts.size == start && searchDocUri == uri) {
                            pageTexts.addAll(ct)
                            pageFolded.addAll(cf)
                        }
                    }
                }

                var truncated = false
                for (i in 0 until total) {
                    if (my != searchToken) {
                        flush()
                        return@Thread
                    }
                    val txt: String
                    val plain: String // sem acentos (é o que fica em cache)
                    if (epubTexts != null) {
                        txt = epubTexts[i]
                        plain = fold(txt)
                    } else if (i < snapshot.size) {
                        txt = snapshot[i]
                        plain = snapshotF[i]
                    } else {
                        txt = synchronized(docLock) {
                            val d = ensureDoc(uri)
                            stripper.setStartPage(i + 1)
                            stripper.setEndPage(i + 1)
                            stripper.getText(d)
                        }.replace(wsRegex, " ").trim()
                        plain = fold(txt)
                        bt.add(txt)
                        bf.add(plain)
                        if (bt.size >= 25) flush()
                    }
                    val fl = if (accents) exact(txt) else plain
                    var from = 0
                    while (true) {
                        val at = fl.indexOf(fq, from)
                        if (at < 0) break
                        if (whole && !isWholeAt(fl, at, fq.length)) {
                            from = at + 1
                            continue
                        }
                        val s = (at - 40).coerceAtLeast(0)
                        val e = (at + fq.length + 60).coerceAtMost(txt.length)
                        val snip = if (s < e) {
                            (if (s > 0) "…" else "") + txt.substring(s, e) + (if (e < txt.length) "…" else "")
                        } else {
                            query
                        }
                        hits.add(SearchHit(i, snip))
                        from = at + fq.length
                        if (hits.size >= MAX_HITS) {
                            truncated = true
                            break
                        }
                    }
                    if (i % 10 == 0) {
                        val msg = "Página ${i + 1} de $total · ${hits.size} resultado(s)"
                        main.post { if (my == searchToken) dlg.setMessage(msg) }
                    }
                    if (truncated) break
                }
                flush()
                val truncatedFinal = truncated
                main.post {
                    if (my != searchToken) return@post
                    dlg.dismiss()
                    showResults(query, accents, whole, hits, truncatedFinal)
                }
            } catch (e: Throwable) {
                main.post {
                    dlg.dismiss()
                    Toast.makeText(this, "Não foi possível buscar neste arquivo.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showResults(
        query: String, accents: Boolean, whole: Boolean, hits: List<SearchHit>, truncated: Boolean
    ) {
        if (isFinishing) return
        if (hits.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Buscar")
                .setMessage("Nenhum resultado para “$query”." + if (docIsEpub || docIsDocx) "" else "\n\nPDFs só de imagem não têm texto para buscar.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        resultsDlg?.dismiss()
        val items = hits.map { "Pág. ${it.page + 1}: ${it.snippet}" }
        val title = if (truncated) "Primeiros $MAX_HITS resultados" else "${hits.size} resultado(s) para “$query”"
        val visited = BooleanArray(hits.size)
        val fgMain = if (night) Color.parseColor("#E6E6E6") else Color.parseColor("#1B1B1B")
        val fgSeen = Color.parseColor("#8A8A8A")
        val bg = if (night) Color.parseColor("#262626") else Color.WHITE
        val titleTv = TextView(this).apply {
            text = title
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(fgMain)
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }
        val lv = android.widget.ListView(this)
        val adapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.textSize = 14f
                v.maxLines = 3
                v.ellipsize = android.text.TextUtils.TruncateAt.END
                v.setTextColor(if (visited[position]) fgSeen else fgMain)
                return v
            }
        }
        lv.adapter = adapter
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        val dlg = android.app.Dialog(this)
        val closeBtn = Button(this).apply {
            text = "FECHAR"
            setOnClickListener { dlg.dismiss() }
        }
        val newBtn = Button(this).apply {
            text = "NOVA BUSCA"
            setOnClickListener {
                dlg.dismiss()
                showSearchDialog()
            }
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(newBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(closeBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(titleTv)
        col.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        col.addView(btnRow)
        lv.setOnItemClickListener { _, _, which, _ ->
            // a janela continua aberta: dá para tocar nas outras ocorrências sem refazer a busca
            visited[which] = true
            adapter.notifyDataSetChanged()
            openSearchResult(hits[which].page, query, accents, whole)
        }
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dlg.setCanceledOnTouchOutside(false)
        dlg.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.42f).toInt())
            setGravity(Gravity.BOTTOM)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) // toques fora da janela chegam ao documento
        }
        dlg.setOnDismissListener { if (resultsDlg === dlg) resultsDlg = null }
        resultsDlg = dlg
        dlg.show()
    }

    private var resultsDlg: android.app.Dialog? = null

    /** Botão de busca: com a lista de resultados aberta, esconde e reexibe a lista; sem ela, abre a busca. */
    private fun onSearchClick() {
        val d = resultsDlg
        if (d != null) {
            if (d.isShowing) d.hide() else d.show()
        } else {
            showSearchDialog()
        }
    }

    private fun openSearchResult(page: Int, query: String, accents: Boolean, whole: Boolean) {
        goToPage(page)
        if (reflowMode) {
            hlPage = page
            hlQuery = query
            hlAccents = accents
            hlWhole = whole
            if (page < pages.size) reflowAdapter.notifyItemChanged(page)
        } else {
            highlightInOriginal(page, query, accents, whole)
        }
    }

    /** Trecho do texto do refluxo que corresponde à busca (ignora acentos e maiúsculas). */
    private fun hlRange(content: String): IntRange? {
        if (hlQuery.isBlank()) return null
        val key: (String) -> String = if (hlAccents) { t: String -> exact(t) } else { t: String -> fold(t) }
        val toks = key(hlQuery).trim().split(wsRegex).filter { it.isNotEmpty() }
        if (toks.isEmpty()) return null
        val f = key(content)
        val fc = if (f.length == content.length) f else content.lowercase()
        var pat = toks.joinToString("\\s+") { Regex.escape(it) }
        if (hlWhole) pat = "(?<![\\p{L}\\p{N}])$pat(?![\\p{L}\\p{N}])"
        val m = Regex(pat).find(fc) ?: return null
        return m.range
    }

    /** No modo Original, marca a primeira ocorrência na página (some ao tocar na tela). */
    private fun highlightInOriginal(pos: Int, query: String, accents: Boolean, whole: Boolean) {
        val key: (String) -> String = if (accents) { t: String -> exact(t) } else { t: String -> fold(t) }
        wordsFor(pos) { words ->
            val fq = key(query).trim()
            if (fq.isEmpty() || words.isEmpty()) return@wordsFor
            val sb = StringBuilder()
            val starts = IntArray(words.size)
            for (i in words.indices) {
                if (i > 0) sb.append(' ')
                starts[i] = sb.length
                sb.append(key(words[i].text))
            }
            var at = sb.indexOf(fq)
            val all = sb.toString()
            while (at >= 0 && whole && !isWholeAt(all, at, fq.length)) at = all.indexOf(fq, at + 1)
            if (at < 0) return@wordsFor
            var a = 0
            var b = 0
            for (i in words.indices) {
                if (starts[i] <= at) a = i
                if (starts[i] <= at + fq.length - 1) b = i
            }
            clearSelection()
            selPage = pos
            selWords = words
            selA = a
            selB = b
            imageAdapter.notifyItemChanged(pos)
        }
    }

    // ------------------------------------------------------------------ seleção (modo original)

    /** Palavras da página, lidas em segundo plano na primeira vez. */
    private fun wordsFor(pos: Int, cb: (List<Word>) -> Unit) {
        if (docIsComic) return
        val cached = wordCache[pos]
        if (cached != null) {
            cb(cached)
            return
        }
        val uri = currentUri ?: return
        val token = loadToken
        textExec.execute {
            val words = try {
                synchronized(docLock) {
                    LinkStripper().extractWords(ensureDoc(uri), pos + 1)
                }
            } catch (_: Throwable) {
                emptyList<Word>()
            }
            main.post {
                if (token != loadToken) return@post
                wordCache[pos] = words
                cb(words)
            }
        }
    }

    private fun startSelection(h: ImageAdapter.ImgVH, x: Float, y: Float) {
        val pos = h.boundPos
        if (pos < 0 || pos >= sizes.size) return
        clearSelection()
        selDragging = true
        selHolder = h
        selPage = pos
        selX = x
        selY = y
        h.img.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        h.root.parent?.requestDisallowInterceptTouchEvent(true)
        wordsFor(pos) { words ->
            if (selPage != pos) return@wordsFor
            if (words.isEmpty()) {
                Toast.makeText(
                    this, "Esta página não tem texto para marcar (parece ser imagem).",
                    Toast.LENGTH_LONG
                ).show()
                clearSelection()
                return@wordsFor
            }
            selWords = words
            val i = nearestWord(h, selX, selY, 50f)
            if (i < 0) {
                clearSelection()
                return@wordsFor
            }
            selA = i
            selB = i
            applySelection(h)
            if (!selDragging) selBar.visibility = View.VISIBLE
        }
    }

    private fun dragSelection(h: ImageAdapter.ImgVH, x: Float, y: Float) {
        selX = x
        selY = y
        if (selA < 0) return
        val i = nearestWord(h, x, y, 1e6f)
        if (i >= 0 && i != selB) {
            selB = i
            applySelection(h)
        }
    }

    private fun endDrag() {
        selDragging = false
        if (selA >= 0) selBar.visibility = View.VISIBLE
    }

    /** Palavra mais próxima do ponto tocado (em pixels da imagem); -1 se estiver longe demais. */
    private fun nearestWord(h: ImageAdapter.ImgVH, x: Float, y: Float, maxDist: Float): Int {
        val pos = h.boundPos
        if (pos != selPage || pos < 0 || pos >= sizes.size) return -1
        val w = h.img.width
        val hh = h.img.height
        if (w == 0 || hh == 0) return -1
        val px = x / w * sizes[pos][0]
        val py = y / hh * sizes[pos][1]
        var best = -1
        var bd = Float.MAX_VALUE
        for (i in selWords.indices) {
            val wd = selWords[i]
            val dx = maxOf(wd.x0 - px, 0f, px - wd.x1)
            val dy = maxOf(wd.y0 - py, 0f, py - wd.y1)
            val d = dx * dx + dy * dy * 4f // dá preferência a palavras na mesma linha
            if (d < bd) {
                bd = d
                best = i
            }
        }
        return if (best >= 0 && bd <= maxDist * maxDist) best else -1
    }

    private fun selectionRects(): List<RectF> {
        if (selA < 0 || selWords.isEmpty()) return emptyList()
        val lo = minOf(selA, selB).coerceIn(0, selWords.size - 1)
        val hi = maxOf(selA, selB).coerceIn(0, selWords.size - 1)
        val out = ArrayList<RectF>()
        var cur: RectF? = null
        for (i in lo..hi) {
            val w = selWords[i]
            val c = cur
            if (c != null && abs(c.top - w.y0) < 3f && abs(c.bottom - w.y1) < 3f &&
                w.x0 >= c.left && w.x0 - c.right < 10f
            ) {
                c.right = maxOf(c.right, w.x1)
            } else {
                val nr = RectF(w.x0, w.y0, w.x1, w.y1)
                out.add(nr)
                cur = nr
            }
        }
        return out
    }

    private fun applySelection(h: ImageAdapter.ImgVH) {
        val pos = h.boundPos
        if (pos < 0 || pos >= sizes.size) return
        h.img.pageW = sizes[pos][0].toFloat()
        h.img.pageH = sizes[pos][1].toFloat()
        h.img.selRects = if (pos == selPage) selectionRects() else emptyList()
        h.img.invalidate()
    }

    private fun selectionText(): String {
        if (selA < 0 || selWords.isEmpty()) return ""
        val lo = minOf(selA, selB).coerceIn(0, selWords.size - 1)
        val hi = maxOf(selA, selB).coerceIn(0, selWords.size - 1)
        val sb = StringBuilder()
        var prev: Word? = null
        for (i in lo..hi) {
            val w = selWords[i]
            val p = prev
            if (p != null) {
                val newLine = abs(w.y1 - p.y1) > 3f
                when {
                    !newLine -> sb.append(' ')
                    p.text.length > 1 && p.text.endsWith("-") &&
                        w.text.firstOrNull()?.isLowerCase() == true -> sb.setLength(sb.length - 1)
                    w.y0 - p.y1 > (p.y1 - p.y0) * 0.45f && w.y0 > p.y1 -> sb.append("\n\n")
                    else -> sb.append(' ')
                }
            }
            sb.append(w.text)
            prev = w
        }
        return sb.toString()
    }

    private fun copySelection() {
        val t = selectionText()
        if (t.isNotBlank()) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Texto", t))
            Toast.makeText(this, "Texto copiado.", Toast.LENGTH_SHORT).show()
        }
        clearSelection()
    }

    private fun clearSelection() {
        val h = selHolder
        selPage = -1
        selA = -1
        selB = -1
        selWords = emptyList()
        selDragging = false
        selHolder = null
        if (h != null) {
            h.img.selRects = emptyList()
            h.img.invalidate()
        }
        if (::selBar.isInitialized) selBar.visibility = View.GONE
    }

    // ---- nitidez com zoom alto: redesenha só a parte visível na resolução total ----
    // null = ainda não calibrado; true = a matriz do PdfRenderer age sobre a página já ajustada ao bitmap;
    // false = a matriz age sobre a página em pontos (72 dpi). Varia entre versões do Android.
    @Volatile
    private var tileRelative: Boolean? = null
    private val tileRunnable = Runnable { updateTiles() }

    private fun scheduleTiles() {
        main.removeCallbacks(tileRunnable)
        main.postDelayed(tileRunnable, 250)
    }

    /** Descobre como esta versão do Android interpreta a matriz (chamado com a página já aberta). */
    private fun probeRelative(page: PdfRenderer.Page, pw: Int, ph: Int): Boolean? {
        val w = (pw / 2).coerceAtLeast(32)
        val h = (ph / 2).coerceAtLeast(32)
        val a = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            a.eraseColor(Color.WHITE)
            b.eraseColor(Color.WHITE)
            page.render(a, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            page.render(b, null, Matrix(), PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val pa = IntArray(w * h)
            val pb = IntArray(w * h)
            a.getPixels(pa, 0, w, 0, 0, w, h)
            b.getPixels(pb, 0, w, 0, 0, w, h)
            if (pa.all { it == Color.WHITE }) return null // página em branco: não dá para concluir
            return pa.contentEquals(pb)
        } finally {
            a.recycle()
            b.recycle()
        }
    }

    private fun updateTiles() {
        if (reflowMode || scaling || currentUri == null) return
        if (docIsImage) {
            updateImageTiles()
            return
        }
        val r = renderer ?: return
        for (i in 0 until list.childCount) {
            val h = list.getChildViewHolder(list.getChildAt(i)) as? ImageAdapter.ImgVH ?: continue
            val img = h.img
            val pos = h.boundPos
            if (pos < 0 || pos >= sizes.size) continue
            val dw = img.width
            val dh = img.height
            if (dw <= 0 || dh <= 0) continue
            val base = (img.drawable as? BitmapDrawable)?.bitmap ?: continue
            if (base.width >= dw - 8) {
                // o desenho da página já está na resolução total: sem pedaço extra
                if (img.tileKey.isNotEmpty()) img.setTile(null, 0, 0, null, "")
                continue
            }
            val vis = Rect()
            if (!img.getLocalVisibleRect(vis) || vis.width() < 8 || vis.height() < 8) continue
            val key = "$pos|$dw|${vis.left},${vis.top},${vis.right},${vis.bottom}"
            if (key == img.tileKey) continue
            val vw = vis.width()
            val vh = vis.height()
            renderExec.execute {
                if (h.boundPos != pos) return@execute
                var out: Bitmap? = null
                synchronized(rendererLock) {
                    val rr = renderer
                    if (rr == null || rr !== r) return@execute
                    try {
                        val page = rr.openPage(pos)
                        try {
                            val pw = page.width
                            val ph = page.height
                            if (tileRelative == null) tileRelative = probeRelative(page, pw, ph)
                            val rel = tileRelative
                            if (rel != null && pw > 0 && ph > 0) {
                                // bitmap com a mesma proporção da página, grande o bastante para a parte visível
                                val tw = maxOf(vw, Math.ceil(vh.toDouble() * pw / ph).toInt())
                                val th = maxOf(vh, Math.ceil(tw.toDouble() * ph / pw).toInt())
                                if (tw.toLong() * th <= 16_000_000L) {
                                    val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                                    b.eraseColor(Color.WHITE)
                                    val m = Matrix()
                                    if (rel) m.setScale(dw.toFloat() / tw, dh.toFloat() / th)
                                    else m.setScale(dw.toFloat() / pw, dh.toFloat() / ph)
                                    m.postTranslate(-vis.left.toFloat(), -vis.top.toFloat())
                                    page.render(b, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    out = b
                                }
                            }
                        } finally {
                            page.close()
                        }
                    } catch (_: Throwable) {
                    }
                }
                val done = out ?: return@execute
                main.post {
                    if (h.boundPos == pos && img.width == dw && img.height == dh) {
                        img.setTile(done, vw, vh, vis, key)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ fotos soltas

    /** Foto: reinicia a abertura do arquivo atual (depois de dar a permissão de acesso aos arquivos). */
    private fun reopenCurrent() {
        val u = currentUri ?: return
        askedStorage = false
        open(u)
    }

    /** Foto: reabre a última foto vista antes de o aplicativo ser fechada na vez anterior. */
    private fun reopenLast() {
        val path = prevSessionImg ?: getSharedPreferences("leitor", MODE_PRIVATE).getString("lastImgPath", null)
        if (path.isNullOrBlank()) {
            Toast.makeText(this, "Ainda não há uma foto anterior para reabrir.", Toast.LENGTH_SHORT).show()
            return
        }
        val f = File(path)
        if (!f.exists()) {
            Toast.makeText(this, "A foto anterior não foi encontrada: ${f.name}", Toast.LENGTH_LONG).show()
            return
        }
        ImageFiles.appCtx = applicationContext
        askedStorage = false
        open(Uri.fromFile(f))
    }

    private var imgLpFired = false
    private val imgLpRun = Runnable {
        if (docIsImage && currentUri != null && !scaling) {
            imgLpFired = true
            lastLinkTap = SystemClock.uptimeMillis()
            root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showImageInfo()
        }
    }

    private fun fmtBytes(n: Long): String {
        val loc = java.util.Locale("pt", "BR")
        val exact = String.format(loc, "%,d", n)
        return when {
            n < 1024L -> "$exact bytes"
            n < 1024L * 1024L -> String.format(loc, "%.2f KB (%s bytes)", n / 1024.0, exact)
            else -> String.format(loc, "%.2f MB (%s bytes)", n / 1048576.0, exact)
        }
    }

    /** Foto: janela com caminho, nome, tamanho e resolução do arquivo que está na tela. */
    private fun showImageInfo() {
        val p = currentPage()
        val f = comicFiles.getOrNull(p) ?: return
        ImageFiles.appCtx = applicationContext
        val total = comicFiles.size
        Thread {
            val copy = f.path.startsWith(cacheDir.path) // cópia interna: a pasta de origem não é conhecida
            var bytes = f.length()
            var dims: IntArray? = null
            try {
                if (bytes <= 0L) bytes = ImageFiles.resolve(f).length()
                dims = ImageFiles.size(f)
            } catch (_: Throwable) {}
            val name = if (copy) currentName + (if (currentExt.isNotEmpty()) ".$currentExt" else "") else f.name
            val folder = if (copy) "não informado pelo aplicativo de origem" else (f.parent ?: "")
            val res = when {
                dims == null -> "não foi possível ler"
                ImageFiles.isSvg(f) -> "imagem vetorial (proporção ${dims[0]} x ${dims[1]})"
                else -> "${dims[0]} x ${dims[1]} pixels"
            }
            val sb = StringBuilder()
            if (total > 1) sb.append("Arquivo ${p + 1} de $total\n\n")
            sb.append("Nome: ").append(name).append("\n\n")
            sb.append("Local: ").append(folder).append("\n\n")
            sb.append("Tamanho: ").append(fmtBytes(bytes)).append("\n\n")
            sb.append("Resolução: ").append(res)
            main.post {
                if (isFinishing) return@post
                val ref = arrayOfNulls<AlertDialog>(1)
                val bDel = dlgBtn("Deletar arquivo", ref) { confirmDeleteImage(f, copy, name) }
                val bOpen = dlgBtn("Abrir local", ref) { openFileLocation(if (copy) null else f) }
                val bShare = dlgBtn("Compartilhar", ref) { shareFile(f, name) }
                val bClose = dlgBtn("Fechar", ref) {}
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(4), dp(16), dp(8))
                    // linha 1: Deletar arquivo (esquerda) e Abrir local (direita); linha 2: Compartilhar (esquerda) e Fechar (direita)
                    addView(btnRow(bDel, bOpen), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(btnRow(bShare, bClose), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                val dlg = AlertDialog.Builder(this)
                    .setTitle("Informações da foto")
                    .setMessage(sb.toString())
                    .setView(bar)
                    .create()
                ref[0] = dlg
                dlg.show()
                balanceBottomMargin(dlg, bar, bClose)
            }
        }.start()
    }

    /** Foto: pede confirmação e deleta o arquivo que está na tela. */
    private fun confirmDeleteImage(f: File, copy: Boolean, name: String) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("Deletar arquivo?")
            .setMessage("O arquivo \"$name\" será apagado do aparelho. Esta ação não pode ser desfeita.")
            .setPositiveButton("Deletar") { _, _ -> deleteImageFile(f, copy) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private var deleteDone: ((Boolean) -> Unit)? = null
    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val cb = deleteDone
        deleteDone = null
        cb?.invoke(r.resultCode == RESULT_OK)
    }

    /** Botão de texto no estilo dos botões das janelas (cor de destaque, maiúsculas), para as janelas com botões próprios. */
    private fun dlgBtn(label: String, ref: Array<AlertDialog?>, act: () -> Unit): androidx.appcompat.widget.AppCompatButton {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(androidx.appcompat.R.attr.colorAccent, tv, true)
        return androidx.appcompat.widget.AppCompatButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = label
            setTextColor(tv.data)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { ref[0]?.dismiss(); act() }
        }
    }

    /** Uma linha de botões: um à esquerda e outro à direita (qualquer um pode faltar). */
    private fun btnRow(left: View?, right: View?): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (left != null) addView(left)
        addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
        if (right != null) addView(right)
    }

    /**
     * Deixa a margem entre o texto dos botões de baixo e a borda inferior da janela igual à margem entre a
     * borda superior e o título (medidas pela linha de base do texto; as folgas das bordas são simétricas).
     */
    private fun balanceBottomMargin(dlg: AlertDialog, bar: View, lastBtn: android.widget.TextView) {
        val decor = dlg.window?.decorView ?: return
        decor.post {
            try {
                val title = dlg.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle) ?: return@post
                val a = IntArray(2)
                val b = IntArray(2)
                title.getLocationInWindow(a)
                lastBtn.getLocationInWindow(b)
                val topGap = a[1] + title.baseline - 0.72f * title.textSize // do alto da janela ao alto das letras do título
                val bottomInk = b[1] + lastBtn.baseline + 0.2f * lastBtn.textSize // base das letras do botão
                val bottomGap = decor.height - bottomInk
                val delta = (topGap - bottomGap).toInt()
                if (abs(delta) > 1) bar.setPadding(bar.paddingLeft, bar.paddingTop, bar.paddingRight, (bar.paddingBottom + delta).coerceAtLeast(0))
            } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------ editor de TXT

    private var txtSaveAsText: (() -> ByteArray)? = null
    private val txtSaveAs = registerForActivityResult(CreateDocPkg("text/plain") { mgrPkg }) { uri ->
        val make = txtSaveAsText
        if (uri != null && make != null) {
            Thread {
                val ok = try {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(make()) } != null
                } catch (_: Throwable) { false }
                main.post {
                    Toast.makeText(this, if (ok) "Arquivo salvo." else "Não foi possível salvar o arquivo.", Toast.LENGTH_LONG).show()
                }
            }.start()
        }
    }

    private val txtNew = registerForActivityResult(CreateDocPkg("text/plain") { mgrPkg }) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri, "wt")?.use { it.write(ByteArray(0)) }
            } catch (_: Throwable) {}
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Throwable) {}
            open(uri)
        }
    }

    /** "Novo" (só TXT): escolhe no gerenciador de arquivos onde criar o novo arquivo TXT e o abre. */
    private fun createNewTxt() {
        askManager("Criar arquivo com", { Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain") }) { pkg ->
            mgrPkg = pkg
            try { txtNew.launch("Novo.txt") } catch (_: Throwable) {
                mgrPkg = null
                try { txtNew.launch("Novo.txt") } catch (_: Throwable) {
                    Toast.makeText(this, "Não foi possível abrir o gerenciador de arquivos.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Grava [bytes] no arquivo original: primeiro pelo endereço do documento, depois pelo caminho do arquivo. */
    private fun writeOriginal(u: Uri, bytes: ByteArray): Boolean {
        try {
            val os = contentResolver.openOutputStream(u, "wt")
            if (os != null) {
                os.use { it.write(bytes) }
                return true
            }
        } catch (_: Throwable) {}
        try {
            val f = ImageFiles.realFile(this, u)
            if (f != null) {
                f.writeBytes(bytes)
                return true
            }
        } catch (_: Throwable) {}
        return false
    }

    /** "Editar arquivo" (só TXT): abre a janela de edição com o texto inteiro do arquivo. */
    private fun showTxtEditor() {
        val u = currentUri ?: return
        Thread {
            val dec = try {
                TxtBook.decode(contentResolver.openInputStream(u)?.use { it.readBytes() } ?: throw java.io.IOException())
            } catch (_: Throwable) {
                try { ImageFiles.realFile(this, u)?.let { TxtBook.readText(it) } } catch (_: Throwable) { null }
            }
            main.post {
                if (isFinishing) return@post
                if (dec == null) {
                    Toast.makeText(this, "Não foi possível ler o arquivo para edição.", Toast.LENGTH_LONG).show()
                    return@post
                }
                openTxtEditor(u, dec)
            }
        }.start()
    }

    private fun openTxtEditor(u: Uri, dec: TxtBook.Decoded) {
        var base = dec.text // texto do último salvamento (ou da abertura): é para ele que o "Desfazer" volta
        val bg = if (night) Color.parseColor("#121212") else Color.parseColor("#FAF8F3")
        val fg = if (night) Color.parseColor("#D6D3CB") else Color.parseColor("#1B1B1B")
        val tv = android.util.TypedValue()
        theme.resolveAttribute(androidx.appcompat.R.attr.colorAccent, tv, true)
        val accent = tv.data
        val dlg = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val edit = android.widget.EditText(this).apply {
            setText(base)
            setTextColor(fg)
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 16f
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setHorizontallyScrolling(false)
            isVerticalScrollBarEnabled = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        fun bytesNow() = TxtBook.encode(edit.text.toString(), dec)
        fun modified() = edit.text.toString() != base
        fun tb(label: String, act: () -> Unit) = androidx.appcompat.widget.AppCompatButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = label
            setTextColor(accent)
            setOnClickListener { act() }
        }
        val bSave = tb("Salvar") {
            val bytes = bytesNow()
            Thread {
                val ok = writeOriginal(u, bytes)
                main.post {
                    if (isFinishing) return@post
                    if (ok) {
                        base = edit.text.toString()
                        Toast.makeText(this, "Arquivo salvo.", Toast.LENGTH_SHORT).show()
                        // o documento mostrado ao fundo passa a ser o texto novo
                        pagesUri = null
                        pagesComplete = false
                        reopenCurrent()
                    } else {
                        Toast.makeText(this, "Sem permissão para gravar neste local. Use \"Salvar como\".", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }
        val bUndo = tb("Desfazer") {
            if (modified()) {
                AlertDialog.Builder(this)
                    .setTitle("Desfazer")
                    .setMessage("Remover todas as alterações feitas no texto?")
                    .setPositiveButton("Desfazer") { _, _ -> edit.setText(base) }
                    .setNegativeButton("Cancelar", null)
                    .show()
            } else Toast.makeText(this, "Não há alterações.", Toast.LENGTH_SHORT).show()
        }
        val bSaveAs = tb("Salvar como") {
            txtSaveAsText = { bytesNow() }
            val nm = if (currentFullName.isNotBlank()) currentFullName else "arquivo.txt"
            askManager("Salvar com", { Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain") }) { pkg ->
                mgrPkg = pkg
                try { txtSaveAs.launch(nm) } catch (_: Throwable) {
                    mgrPkg = null
                    try { txtSaveAs.launch(nm) } catch (_: Throwable) {
                        Toast.makeText(this, "Não foi possível abrir o gerenciador de arquivos.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        val title = TextView(this).apply {
            text = currentFullName.ifBlank { "Editar arquivo" }
            setTextColor(fg)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(4))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(6))
            for (b in listOf(bSave, bUndo, bSaveAs)) addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val root0 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dlg.setContentView(root0)
        dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bg))
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.setCanceledOnTouchOutside(false)
        // voltar: se houver alterações não salvas, pergunta antes de descartar
        dlg.setOnKeyListener { _, code, ev ->
            if (code == android.view.KeyEvent.KEYCODE_BACK && ev.action == android.view.KeyEvent.ACTION_UP) {
                if (modified()) {
                    AlertDialog.Builder(this)
                        .setTitle("Alterações não salvas")
                        .setMessage("Fechar a edição e descartar as alterações?")
                        .setPositiveButton("Descartar") { _, _ -> dlg.dismiss() }
                        .setNegativeButton("Continuar editando", null)
                        .show()
                } else dlg.dismiss()
                true
            } else false
        }
        dlg.show()
    }

    /** Compartilha o documento aberto (Configurar). */
    private fun shareCurrent() {
        val f: File? = currentUri?.let { try { ImageFiles.realFile(this, it) } catch (_: Throwable) { null } }
        shareFile(f, if (f != null) null else currentName + (if (currentExt.isNotEmpty()) ".$currentExt" else ""))
    }

    /** Abre a lista de aplicativos do Android para enviar o arquivo (WhatsApp, Facebook, gerenciador de arquivos...). */
    private fun shareFile(f: File?, displayName: String?) {
        var uri: Uri? = null
        var name = displayName
        if (f != null && f.isFile && f.canRead()) {
            name = displayName ?: f.name
            uri = Uri.Builder().scheme("content").authority("$packageName.share").appendPath("f")
                .appendQueryParameter("p", f.absolutePath).appendQueryParameter("n", name).build()
        } else {
            val cu = currentUri
            if (cu != null && cu.scheme == "content") uri = cu
        }
        if (uri == null) {
            Toast.makeText(this, "Não foi possível compartilhar este arquivo.", Toast.LENGTH_LONG).show()
            return
        }
        val ext = (name ?: "").substringAfterLast('.', "").lowercase()
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        try {
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = android.content.ClipData.newRawUri(name ?: "arquivo", uri)
            startActivity(Intent.createChooser(send, "Compartilhar").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Throwable) {
            Toast.makeText(this, "Não foi possível compartilhar este arquivo.", Toast.LENGTH_LONG).show()
        }
    }

    /** Nome mostrado para cada gerenciador na janela "Abrir local". */
    private fun mgrLabel(pkg: String): String {
        if (pkg == "com.alphainventor.filemanager") return "Gerenciador de arquivos"
        return try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Throwable) { pkg }
    }

    /**
     * Pede ao usuário o gerenciador de arquivos (sistema ou File Manager Plus) para um pedido de abrir/criar documento,
     * com o mesmo layout do "Abrir local". Só entram os que sabem tratar o pedido [mk]; com 0 ou 1 não pergunta.
     * [go] recebe o pacote escolhido (null = padrão do sistema).
     */
    private fun askManager(title: String, mk: () -> Intent, go: (String?) -> Unit) {
        val ok = ArrayList<String>()
        for (pkg in listOf("com.google.android.documentsui", "com.alphainventor.filemanager")) {
            try { if (packageManager.queryIntentActivities(mk().setPackage(pkg), 0).isNotEmpty()) ok.add(pkg) } catch (_: Throwable) {}
        }
        val sp = getSharedPreferences("leitor", MODE_PRIVATE)
        val saved = sp.getString("localMgr", "") ?: ""
        if (saved.isNotEmpty() && ok.contains(saved)) { go(saved); return }
        if (ok.isEmpty()) { go(null); return }
        if (ok.size == 1) { go(ok[0]); return }
        val pm = packageManager
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = ok.size
            override fun getItem(i: Int) = ok[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, parent: ViewGroup?): View {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                }
                val icon = ImageView(this@MainActivity)
                try { icon.setImageDrawable(pm.getApplicationIcon(ok[i])) } catch (_: Throwable) {}
                row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))
                row.addView(TextView(this@MainActivity).apply {
                    text = mgrLabel(ok[i])
                    textSize = 16f
                    setPadding(dp(16), 0, 0, 0)
                })
                return row
            }
        }
        val lv = android.widget.ListView(this)
        lv.adapter = adapter
        val never = CheckBox(this).apply {
            text = "Não mostrar novamente"
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(never, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(4), dp(16), 0) })
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .create()
        lv.setOnItemClickListener { _, _, w, _ ->
            if (never.isChecked) sp.edit().putString("localMgr", ok[w]).apply()
            dlg.dismiss()
            go(ok[w])
        }
        dlg.show()
    }

    /** Abre o gerenciador de arquivos na pasta do arquivo aberto. [file] = arquivo conhecido; null = usa o endereço do documento atual. */
    private fun openFileLocation(file: File?) {
        val f: File? = file ?: currentUri?.let { u ->
            try { ImageFiles.realFile(this, u) } catch (_: Throwable) { null }
        }
        val dir = f?.parentFile
        if (f == null || dir == null || dir.path.startsWith(cacheDir.path) || dir.path.startsWith(filesDir.path)) {
            Toast.makeText(this, "O aplicativo de origem não informou o local deste arquivo. Abra-o pelo botão Abrir.", Toast.LENGTH_LONG).show()
            return
        }
        val path = dir.path
        val docId = when {
            path.startsWith("/storage/emulated/0") -> "primary:" + path.removePrefix("/storage/emulated/0").trimStart('/')
            path.startsWith("/sdcard") -> "primary:" + path.removePrefix("/sdcard").trimStart('/')
            path.startsWith("/storage/") -> {
                val rest = path.removePrefix("/storage/")
                val i = rest.indexOf('/')
                if (i < 0) "$rest:" else rest.substring(0, i) + ":" + rest.substring(i + 1)
            }
            else -> null
        }
        if (docId == null) {
            Toast.makeText(this, "Local: $path", Toast.LENGTH_LONG).show()
            return
        }
        val docUri = android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
        fun go(i: Intent): Boolean = try {
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            true
        } catch (_: Throwable) { false }
        // 0) até dois gerenciadores que sabem abrir uma pasta: o do sistema e o File Manager Plus (se instalados)
        try { android.os.StrictMode.setVmPolicy(android.os.StrictMode.VmPolicy.Builder().build()) } catch (_: Throwable) {}
        try {
            val dUri = Uri.fromFile(dir)
            val cand = ArrayList<Pair<String, Intent>>()
            cand.add("com.google.android.documentsui" to Intent(Intent.ACTION_VIEW)
                .setDataAndType(docUri, "vnd.android.document/directory").setPackage("com.google.android.documentsui"))
            cand.add("com.alphainventor.filemanager" to Intent(Intent.ACTION_VIEW)
                .setDataAndType(dUri, "resource/folder").setPackage("com.alphainventor.filemanager"))
            val ok = cand.filter {
                it.second.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                try { packageManager.queryIntentActivities(it.second, 0).isNotEmpty() } catch (_: Throwable) { false }
            }
            val sp = getSharedPreferences("leitor", MODE_PRIVATE)
            val saved = sp.getString("localMgr", "") ?: ""
            val pref = ok.firstOrNull { it.first == saved }
            if (pref != null) {
                if (go(pref.second)) return
            } else if (ok.size == 1) {
                if (go(ok[0].second)) return
            } else if (ok.size > 1) {
                val pm = packageManager
                val adapter = object : android.widget.BaseAdapter() {
                    override fun getCount() = ok.size
                    override fun getItem(i: Int) = ok[i]
                    override fun getItemId(i: Int) = i.toLong()
                    override fun getView(i: Int, v: View?, parent: ViewGroup?): View {
                        val row = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(20), dp(10), dp(20), dp(10))
                        }
                        val pkg = ok[i].first
                        val icon = ImageView(this@MainActivity)
                        try { icon.setImageDrawable(pm.getApplicationIcon(pkg)) } catch (_: Throwable) {}
                        row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))
                        val label = mgrLabel(pkg)
                        row.addView(TextView(this@MainActivity).apply {
                            text = label
                            textSize = 16f
                            setPadding(dp(16), 0, 0, 0)
                        })
                        return row
                    }
                }
                val lv = android.widget.ListView(this)
                lv.adapter = adapter
                val never = CheckBox(this).apply {
                    text = "Não mostrar novamente"
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(never, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(4), dp(16), 0) })
                }
                val dlg = AlertDialog.Builder(this)
                    .setTitle("Abrir local com")
                    .setView(box)
                    .setNegativeButton("Cancelar", null)
                    .create()
                lv.setOnItemClickListener { _, _, w, _ ->
                    if (never.isChecked) sp.edit().putString("localMgr", ok[w].first).apply()
                    dlg.dismiss()
                    if (!go(ok[w].second)) Toast.makeText(this, "Não foi possível abrir: ${f.path}", Toast.LENGTH_LONG).show()
                }
                dlg.show()
                return
            }
        } catch (_: Throwable) {}
        // 1) gerenciadores que aceitam o endereço do documento (pasta)
        for (t in listOf("vnd.android.document/directory", "resource/folder", "application/x-directory")) {
            if (go(Intent(Intent.ACTION_VIEW).setDataAndType(docUri, t))) return
        }
        // 2) gerenciadores (Xiaomi/MIUI e outros) que aceitam o caminho da pasta
        try { android.os.StrictMode.setVmPolicy(android.os.StrictMode.VmPolicy.Builder().build()) } catch (_: Throwable) {}
        val dirUri = Uri.fromFile(dir)
        for (t in listOf("resource/folder", "vnd.android.document/directory", "application/x-directory", "*/*")) {
            if (go(Intent(Intent.ACTION_VIEW).setDataAndType(dirUri, t))) return
        }
        for (pkg in listOf("com.mi.android.globalFileexplorer", "com.android.fileexplorer", "com.google.android.apps.nbu.files", "com.sec.android.app.myfiles")) {
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(dirUri, "resource/folder").setPackage(pkg)
            if (go(i)) return
        }
        // 3) seletor de arquivos do sistema, já na pasta do arquivo
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, docUri)
        if (go(pick)) {
            Toast.makeText(this, "Pasta: ${dir.path}", Toast.LENGTH_LONG).show()
            return
        }
        // nenhum gerenciador aceitou: copia o caminho
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("caminho", f.path))
        } catch (_: Throwable) {}
        Toast.makeText(this, "Não foi possível abrir o gerenciador de arquivos. Caminho copiado: ${f.path}", Toast.LENGTH_LONG).show()
    }

    /** TESTE: mostra quais aplicativos respondem a cada tipo de pedido de pasta/arquivo (para ajustar o "Abrir local"). */
    private fun showLocalDiag() {
        val sb = StringBuilder("Versão teste: abrir-local v4\n")
        val f: File? = currentUri?.let { try { ImageFiles.realFile(this, it) } catch (_: Throwable) { null } }
        val dir = f?.parentFile
        sb.append("Arquivo: ").append(f?.path ?: "(desconhecido)").append("\n\n")
        val docId = dir?.path?.let { pth ->
            when {
                pth.startsWith("/storage/emulated/0") -> "primary:" + pth.removePrefix("/storage/emulated/0").trimStart('/')
                pth.startsWith("/storage/") -> { val r = pth.removePrefix("/storage/"); val i = r.indexOf('/'); if (i < 0) "$r:" else r.substring(0, i) + ":" + r.substring(i + 1) }
                else -> null
            }
        }
        val docUri = docId?.let { android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", it) }
        val dUri = dir?.let { Uri.fromFile(it) }
        val tests = ArrayList<Pair<String, Intent>>()
        tests.add("OPEN_DOCUMENT */*" to Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
        tests.add("GET_CONTENT */*" to Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
        tests.add("OPEN_DOCUMENT_TREE" to Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        if (docUri != null) {
            for (t in listOf("vnd.android.document/directory", "resource/folder", "application/x-directory"))
                tests.add("VIEW doc:// $t" to Intent(Intent.ACTION_VIEW).setDataAndType(docUri, t))
        }
        if (dUri != null) {
            for (t in listOf("resource/folder", "vnd.android.document/directory", "application/x-directory", "*/*"))
                tests.add("VIEW file:// $t" to Intent(Intent.ACTION_VIEW).setDataAndType(dUri, t))
        }
        for ((name, it) in tests) {
            sb.append(name).append(":\n")
            try {
                val l = packageManager.queryIntentActivities(it, android.content.pm.PackageManager.MATCH_ALL)
                if (l.isEmpty()) sb.append("   (nenhum)\n")
                for (r in l) sb.append("   ").append(r.activityInfo.packageName).append("\n")
            } catch (e: Throwable) { sb.append("   erro: ").append(e.message).append("\n") }
        }
        sb.append("\nApps de arquivos instalados:\n")
        try {
            for (pi in packageManager.getInstalledPackages(0)) {
                val n = pi.packageName.lowercase()
                if (n.contains("file") || n.contains("explorer") || n.contains("documentsui") || n.contains("manager")) sb.append("   ").append(pi.packageName).append("\n")
            }
        } catch (e: Throwable) { sb.append("   erro: ").append(e.message).append("\n") }
        val txt = sb.toString()
        val tv = TextView(this).apply { text = txt; textSize = 13f; setPadding(dp(16), dp(8), dp(16), dp(8)); setTextIsSelectable(true) }
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this)
            .setTitle("Teste: Abrir local")
            .setView(sv)
            .setNeutralButton("Copiar") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("teste", txt))
                Toast.makeText(this, "Copiado.", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Fechar", null)
            .show()
    }

    private var pendingDelFile: File? = null
    private var pendingDelCopy = false
    private val writePermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        val pf = pendingDelFile
        pendingDelFile = null
        if (pf != null) deleteImageFile(pf, pendingDelCopy, true)
        else if (pendingTxtDel) {
            pendingTxtDel = false
            deleteTxtFile(true)
        }
    }

    private var pendingTxtDel = false

    /** Fecha o documento aberto sem sair do aplicativo: volta à tela inicial (só o botão Abrir). */
    /** Faixa fina do alto: num documento, vai à tela inicial; na tela inicial, volta ao documento de onde se saiu. */
    private var topTap: Runnable? = null // 1º toque na faixa do alto, à espera de um possível 2º

    /**
     * Faixa do alto com documento aberto: 1 toque oculta o menu e o número da página (como o toque no centro);
     * 2 toques vão para a tela inicial. Na tela inicial, 1 toque volta à tela anterior.
     */
    private fun onTopBtnTap() {
        val pending = topTap
        topTap = null
        if (pending != null) main.removeCallbacks(pending)
        if (currentUri == null || pending != null) {
            onTopBtn()
            return
        }
        val uri = currentUri
        val r = Runnable {
            topTap = null
            if (currentUri == uri && barVisible) toggleBar()
        }
        topTap = r
        main.postDelayed(r, android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
    }

    private fun onTopBtn() {
        val u = currentUri
        if (u != null) {
            try { savePage(true) } catch (_: Throwable) {} // guarda a página/posição para voltar exatamente onde estava
            lastDocUri = u
            closeDocument(false)
        } else {
            val back = lastDocUri
            if (back == null) {
                Toast.makeText(this, "Ainda não foi aberto nenhum arquivo nesta sessão", Toast.LENGTH_SHORT).show()
            } else {
                open(back)
            }
        }
    }

    private fun closeDocument(deleted: Boolean = true) {
        val u = currentUri
        loadToken++
        if (deleted) rememberPage = false
        main.removeCallbacks(savePageRunnable)
        clearSelection()
        if (deleted && u != null) removeRecent(u.toString())
        currentUri = null
        txtHome = false
        currentKey = ""
        currentFullName = ""
        docKind = ""; slideKind = ""; docIsMobi = false; docIsEpub = false; docIsDocx = false; docIsOdt = false; docIsDoc = false
        docIsTxt = false; docIsComic = false; docIsImage = false
        pages.clear()
        reflowTargets.clear()
        pagesUri = null
        pagesComplete = false
        pendingPage = -1
        sizes.clear()
        sizesUri = null
        comicFiles = ArrayList()
        reflowAdapter.notifyDataSetChanged()
        imageAdapter.notifyDataSetChanged()
        status.text = "Toque em Abrir e escolha um PDF, DOC, DOCX, ODT, TXT, EPUB, CBZ, CBR ou CB7."
        if (!barVisible) toggleBar()
        applyMode()
        applyTheme()
        updateLabels()
        updatePageIndicator()
    }

    /** TXT: pede confirmação e deleta o arquivo aberto. */
    private fun confirmDeleteTxt() {
        if (isFinishing || currentUri == null) return
        AlertDialog.Builder(this)
            .setTitle("Deletar arquivo?")
            .setMessage("O arquivo \"$currentFullName\" será apagado do aparelho. Esta ação não pode ser desfeita.")
            .setPositiveButton("Deletar") { _, _ -> deleteTxtFile(false) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun deleteTxtFile(permAsked: Boolean) {
        val u = currentUri ?: return
        ImageFiles.appCtx = applicationContext
        if (!permAsked && android.os.Build.VERSION.SDK_INT <= 29 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingTxtDel = true
            writePermLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        val done = {
            if (!isFinishing) {
                Toast.makeText(this, "Arquivo deletado.", Toast.LENGTH_SHORT).show()
                closeDocument() // o leitor continua aberto, na tela inicial
            }
        }
        val failed = {
            Toast.makeText(this, "Não foi possível deletar o arquivo.", Toast.LENGTH_LONG).show()
        }
        Thread {
            val real: File? = try { ImageFiles.realFile(this, u) } catch (_: Throwable) { null }
            val gone = { real != null && !real.exists() }
            var ok = false
            // 1) arquivo escolhido pelo seletor do Android (documento)
            try {
                if (u.scheme == "content" && android.provider.DocumentsContract.isDocumentUri(this, u))
                    ok = android.provider.DocumentsContract.deleteDocument(contentResolver, u)
            } catch (_: Throwable) {}
            if (ok && real != null && real.exists()) ok = false
            // 2) pelo caminho do arquivo
            if (!ok) try { if (real != null) ok = real.delete() || !real.exists() } catch (_: Throwable) {}
            if (ok) {
                try { if (real != null) android.media.MediaScannerConnection.scanFile(applicationContext, arrayOf(real.path), null, null) } catch (_: Throwable) {}
                main.post { done() }
                return@Thread
            }
            // 3) pelo índice de mídia, com a autorização do Android
            var mu: Uri? = null
            try { if (real != null) mu = ImageFiles.mediaUri(real) } catch (_: Throwable) {}
            if (mu == null && u.scheme == "content") mu = u
            val m = mu
            if (m == null) {
                main.post { failed() }
                return@Thread
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val ps = android.provider.MediaStore.createDeleteRequest(contentResolver, listOf(m)).intentSender
                    main.post {
                        deleteDone = { good -> if (good) done() else failed() }
                        try { deleteLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(ps).build()) } catch (_: Throwable) { deleteDone = null; failed() }
                    }
                    return@Thread
                }
                try {
                    ok = contentResolver.delete(m, null, null) > 0
                } catch (e: Throwable) {
                    if (android.os.Build.VERSION.SDK_INT >= 29 && e is android.app.RecoverableSecurityException) {
                        val ps = e.userAction.actionIntent.intentSender
                        main.post {
                            deleteDone = { good ->
                                if (good) {
                                    Thread {
                                        val d = try { contentResolver.delete(m, null, null) > 0 } catch (_: Throwable) { false }
                                        main.post { if (d || gone()) done() else failed() }
                                    }.start()
                                } else failed()
                            }
                            try { deleteLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(ps).build()) } catch (_: Throwable) { deleteDone = null; failed() }
                        }
                        return@Thread
                    }
                }
            } catch (_: Throwable) { ok = false }
            if (ok && real != null && real.exists()) ok = false
            main.post { if (ok) done() else failed() }
        }.start()
    }

    private fun deleteImageFile(f: File, copy: Boolean, permAsked: Boolean = false) {
        ImageFiles.appCtx = applicationContext
        // Android 10 e anteriores: apagar arquivos de outros apps exige a permissão de gravação
        if (!permAsked && android.os.Build.VERSION.SDK_INT <= 29 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingDelFile = f
            pendingDelCopy = copy
            writePermLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        val origUri = currentUri
        val p0 = currentPage()
        val rest = comicFiles.filter { it.path != f.path }
        val afterDelete = {
            try { android.media.MediaScannerConnection.scanFile(applicationContext, arrayOf(f.path), null, null) } catch (_: Throwable) {}
            if (!isFinishing) {
                Toast.makeText(this, "Arquivo deletado.", Toast.LENGTH_SHORT).show()
                if (copy || rest.isEmpty()) closeDocument() // não há mais fotos: o leitor fica aberto, na tela inicial
                else open(Uri.fromFile(rest[p0.coerceIn(0, rest.size - 1)]))
            }
        }
        val failed = {
            val t = if (!copy) f else origUri?.let { ImageFiles.realFile(this, it) }
            val info = if (t != null) " (${t.path}; ainda existe: ${t.exists()}; gravação liberada: ${
                if (android.os.Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
                else checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED})" else ""
            Toast.makeText(this, "Não foi possível deletar o arquivo$info.", Toast.LENGTH_LONG).show()
        }
        Thread {
            // arquivo real: o próprio, ou (cópia interna) o de origem
            val target: File? = if (!copy) f else origUri?.let { ImageFiles.realFile(this, it) }
            var ok = false
            try {
                if (target != null) ok = target.delete() || !target.exists()
            } catch (_: Throwable) {}
            if (ok) {
                if (copy) try { f.delete() } catch (_: Throwable) {}
                main.post { afterDelete() }
                return@Thread
            }
            // sem permissão de gravação direta: apaga pelo índice de mídia, com a autorização do Android
            var uri: Uri? = null
            try { if (target != null) uri = ImageFiles.mediaUri(target) } catch (_: Throwable) {}
            if (uri == null && origUri != null && origUri.scheme == "content") uri = origUri
            val u = uri
            if (u == null) {
                main.post { failed() }
                return@Thread
            }
            val finishCopy = { if (copy) try { f.delete() } catch (_: Throwable) {} }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val ps = android.provider.MediaStore.createDeleteRequest(contentResolver, listOf(u)).intentSender
                    main.post {
                        deleteDone = { good -> if (good) { finishCopy(); afterDelete() } else failed() }
                        try { deleteLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(ps).build()) } catch (_: Throwable) { deleteDone = null; failed() }
                    }
                    return@Thread
                }
                // Android 10 e anteriores: tenta apagar; se pedir autorização, mostra o aviso do sistema
                try {
                    if (u.scheme == "content" && android.provider.DocumentsContract.isDocumentUri(this, u)) {
                        ok = android.provider.DocumentsContract.deleteDocument(contentResolver, u)
                    } else ok = contentResolver.delete(u, null, null) > 0
                } catch (e: Throwable) {
                    if (android.os.Build.VERSION.SDK_INT >= 29 && e is android.app.RecoverableSecurityException) {
                        val ps = e.userAction.actionIntent.intentSender
                        main.post {
                            deleteDone = { good ->
                                if (good) {
                                    Thread {
                                        val d = try { contentResolver.delete(u, null, null) > 0 } catch (_: Throwable) { false }
                                        main.post { if ((d || target == null) && (target == null || !target.exists())) { finishCopy(); afterDelete() } else failed() }
                                    }.start()
                                } else failed()
                            }
                            try { deleteLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(ps).build()) } catch (_: Throwable) { deleteDone = null; failed() }
                        }
                        return@Thread
                    }
                }
            } catch (_: Throwable) {
                ok = false
            }
            if (ok && target != null && target.exists()) ok = false // o índice foi alterado, mas o arquivo continua
            if (ok) { finishCopy(); main.post { afterDelete() } } else main.post { failed() }
        }.start()
    }

    /** Foto: OCR da foto que está na tela (idioma, zona marcada e cópia do texto). */
    private fun startOcr() {
        val p = currentPage()
        val f = comicFiles.getOrNull(p)
        val sz = sizes.getOrNull(p)
        if (f == null || sz == null) {
            Toast.makeText(this, "Abra uma foto primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        ImageFiles.appCtx = applicationContext
        OcrTool.start(this, f, sz)
    }

    /** Foto aberta: as demais fotos da mesma pasta viram as "páginas" (ordem crescente dos nomes). */
    private fun File.isImageFile(): Boolean = ImageFiles.isImageName(name) && !isDirectory

    private fun showImages(uri: Uri, token: Int) {
        ImageFiles.appCtx = applicationContext
        comicFiles = ArrayList()
        comicNames = emptyList()
        sizes.clear()
        imageAdapter.notifyDataSetChanged()
        infoRequested.clear()
        imgLastPage = -1
        status.text = "Abrindo…"
        Thread {
            android.os.Process.setThreadPriority(9)
            try {
                setLoad(token, 0)
                val old = epubZip
                epubZip = null
                try { old?.close() } catch (_: Throwable) {}
                var files: List<File>? = null
                var idx = 0
                var needAccess = false
                var why = ""
                val real = ImageFiles.realFile(this@MainActivity, uri)
                if (real != null) {
                    val dir = real.parentFile
                    var all: List<File>? = try { dir?.listFiles()?.toList() } catch (_: Throwable) { null }
                    if (all.isNullOrEmpty() && dir != null) {
                        // alternativa: o índice de arquivos do Android (vale com o acesso a todos os arquivos)
                        all = ImageFiles.listViaMediaStore(this@MainActivity, dir)
                    }
                    val l = (all ?: emptyList()).filter { it.isImageFile() }
                        .sortedWith { a, b -> ComicBook.natural.compare(a.name, b.name) }
                    var i = l.indexOfFirst { it.absolutePath == real.absolutePath }
                    if (i < 0) i = l.indexOfFirst { it.name.equals(real.name, true) }
                    if (l.isNotEmpty() && i >= 0) {
                        files = l
                        idx = i
                    } else if (l.size > 1 || (l.isNotEmpty() && i < 0)) {
                        // a foto aberta não está na lista (caminho diferente): usa a lista mesmo assim
                        files = listOf(real) + l.filter { !it.name.equals(real.name, true) }
                        files = files.sortedWith { a, b -> ComicBook.natural.compare(a.name, b.name) }
                        idx = files.indexOfFirst { it.name.equals(real.name, true) }.coerceAtLeast(0)
                    }
                    if (files == null) {
                        if (!ImageFiles.hasAllFilesAccess(this@MainActivity)) {
                            needAccess = true
                            why = "sem permissão de acesso aos arquivos"
                        } else why = "não foi possível listar a pasta — arquivo: ${real.path} (existe: ${real.exists()}, legível: ${real.canRead()}); pasta: ${dir?.path} (${all?.size ?: -1} itens, ${l.size} fotos)"
                    }
                    if (files == null && real.canRead()) files = listOf(real)
                } else why = "o aplicativo de origem não informou a pasta da foto (abra pelo botão Abrir, escolhendo a foto no armazenamento do aparelho)"

                if (files == null) {
                    val f = File(cacheDir, "img_one_${System.identityHashCode(this@MainActivity)}.${currentExt.ifEmpty { "jpg" }}")
                    copyUri(uri, f, token, 0, 90)
                    files = listOf(f)
                    idx = 0
                }
                val list0: List<File> = files
                val first = ImageFiles.size(list0[idx]) ?: intArrayOf(1000, 1500)
                main.post {
                    if (token != loadToken) return@post
                    comicFiles = ArrayList(list0)
                    for (k in list0.indices) sizes.add(first)
                    imageAdapter.notifyDataSetChanged()
                    status.text = "${list0.size} fotos"
                    loadPct = if (list0.size > 1) 20 else -1
                    refreshLoadIndicator()
                    pendingPage = idx
                    imgLastPage = idx
                    restorePending()
                    pendingPage = -1
                    updatePageIndicator()
                    if (needAccess) askStorageAccess()
                    if (list0.size == 1 && why.isNotEmpty()) {
                        Toast.makeText(this@MainActivity, "Só esta foto foi aberta: $why.", Toast.LENGTH_LONG).show()
                    }
                }
                // mede as demais, das mais próximas da foto aberta para as mais distantes
                val order = ArrayList<Int>()
                for (d in 1 until list0.size) {
                    if (idx + d < list0.size) order.add(idx + d)
                    if (idx - d >= 0) order.add(idx - d)
                }
                var diffs = ArrayList<IntArray>()
                for ((n, i) in order.withIndex()) {
                    if (token != loadToken) return@Thread
                    val d = ImageFiles.size(list0[i]) ?: intArrayOf(1000, 1500)
                    if (d[0] != first[0] || d[1] != first[1]) diffs.add(intArrayOf(i, d[0], d[1]))
                    if (n % 8 == 7 || n == order.size - 1) {
                        setLoad(token, 20 + (80L * (n + 1) / order.size).toInt())
                        val batch = diffs
                        diffs = ArrayList()
                        main.post {
                            if (token != loadToken) return@post
                            for (x in batch) {
                                if (x[0] < sizes.size) {
                                    sizes[x[0]] = intArrayOf(x[1], x[2])
                                    imageAdapter.notifyItemChanged(x[0])
                                }
                            }
                        }
                    }
                }
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                }
            } catch (e: Throwable) {
                main.post {
                    if (token != loadToken) return@post
                    loadPct = -1
                    refreshLoadIndicator()
                    status.text = "Não foi possível abrir a foto."
                    Toast.makeText(this@MainActivity, "Não foi possível abrir a foto: ${e.message ?: "erro"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Sem acesso à pasta: pergunta uma vez se o usuário quer permitir para trocar de foto. */
    private fun askStorageAccess() {
        if (askedStorage) return
        askedStorage = true
        AlertDialog.Builder(this)
            .setTitle("Trocar de foto")
            .setMessage("Para passar para as outras fotos da pasta, o aplicativo precisa de permissão para acessar os arquivos. Permitir agora? Depois de permitir, abra a foto de novo pelo botão \"Reabrir arquivo atual\" no painel acima.")
            .setPositiveButton("Permitir") { _, _ ->
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                        } catch (_: Throwable) {
                            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        }
                    } else {
                        requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 77)
                    }
                } catch (_: Throwable) {}
            }
            .setNegativeButton("Agora não", null)
            .show()
    }

    /** Foto que acabou de entrar (deslize ou toque lateral) com zoom: aparece centralizada, sem herdar a posição da anterior. */
    private fun centerImageIfNew() {
        if (!docIsImage || list.adapter?.itemCount == 0) return
        val p = currentPage()
        if (p == imgLastPage) return
        imgLastPage = p
        if (zoom <= 1f) return
        val t0 = SystemClock.uptimeMillis()
        // repete por ~1,5 s: se o tamanho da página ainda mudar depois da chegada, o centro é refeito (parando se o dedo tocar)
        for (d in longArrayOf(0, 80, 200, 450, 700, 1000, 1500)) {
            list.postDelayed({
                if (!docIsImage || currentPage() != p || lastDownAt > t0) return@postDelayed
                val cx = ((listWidth - hScroll.width) / 2).coerceAtLeast(0)
                if (hScroll.scrollX != cx) hScroll.scrollTo(cx, 0)
                val sv = lm().findViewByPosition(p) as? ScrollView
                val c = sv?.getChildAt(0)
                if (sv != null && c != null) sv.scrollTo(0, ((c.height - sv.height) / 2).coerceAtLeast(0))
            }, d)
        }
    }

    /** Zoom alto em fotos: redesenha só a parte visível na resolução total. */
    private fun updateImageTiles() {
        for (i in 0 until list.childCount) {
            val h = list.getChildViewHolder(list.getChildAt(i)) as? ImageAdapter.ImgVH ?: continue
            val img = h.img
            val pos = h.boundPos
            if (pos < 0 || pos >= sizes.size) continue
            val dw = img.width
            val dh = img.height
            if (dw <= 0 || dh <= 0) continue
            val base = (img.drawable as? BitmapDrawable)?.bitmap ?: continue
            if (base.width >= dw - 8) {
                if (img.tileKey.isNotEmpty()) img.setTile(null, 0, 0, null, "")
                continue
            }
            val file = comicFiles.getOrNull(pos) ?: continue
            val vis = Rect()
            if (!img.getLocalVisibleRect(vis) || vis.width() < 8 || vis.height() < 8) continue
            val key = "$pos|$dw|${vis.left},${vis.top},${vis.right},${vis.bottom}"
            if (key == img.tileKey) continue
            val sz = sizes[pos]
            val src = RectF(
                vis.left.toFloat() * sz[0] / dw, vis.top.toFloat() * sz[1] / dh,
                vis.right.toFloat() * sz[0] / dw, vis.bottom.toFloat() * sz[1] / dh
            )
            val vw = vis.width()
            val vh = vis.height()
            renderExec.execute {
                if (h.boundPos != pos) return@execute
                val out = ImageFiles.decodeRegion(file, sz, src, vw, vh) ?: return@execute
                main.post {
                    if (h.boundPos == pos && img.width == dw && img.height == dh && docIsImage) {
                        img.setTile(out, out.width, out.height, vis, key)
                    }
                }
            }
        }
    }

    /** Lê e reduz uma figura do EPUB fora da tela principal; [done] roda na tela principal. */
    private fun loadEpubImage(name: String, done: (Bitmap?) -> Unit) {
        epubBmp.get(name)?.let { done(it); return }
        val isFile = name.startsWith("/") // figura de PDF: arquivo no cache
        val zip = epubZip
        if (!isFile && zip == null) return
        val maxW = resources.displayMetrics.widthPixels
        val maxH = resources.displayMetrics.heightPixels
        try {
            imgExec.execute {
                val bmp = try {
                    val e = if (isFile) null else (zip!!.getEntry(name) ?: throw IllegalStateException())
                    val open: () -> java.io.InputStream = {
                        if (isFile) java.io.FileInputStream(name) else zip!!.getInputStream(e)
                    }
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    open().use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
                    var sample = 1
                    while (o.outWidth / (sample * 2) >= maxW && o.outHeight / (sample * 2) >= maxH) sample *= 2
                    val o2 = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    open().use { android.graphics.BitmapFactory.decodeStream(it, null, o2) }
                } catch (_: Throwable) {
                    null
                }
                if (bmp != null) epubBmp.put(name, bmp)
                main.post { done(bmp) }
            }
        } catch (_: Throwable) {
        }
    }

    /** Toque numa figura do EPUB: abre a figura em tela cheia, com zoom por pinça, arrasto, toque duplo e botões. */
    private fun showImageViewer(name: String) {
        val isPage = name.startsWith("pdfpage:") // página inteira do PDF, desenhada na hora
        val isFile = name.startsWith("/") // figura de PDF: arquivo no cache
        val zip = epubZip
        if (!isFile && !isPage && zip == null) return
        val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val zv = ZoomImageView(this)
        frame.addView(zv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val wait = TextView(this).apply {
            text = if (isPage) "Carregando página…" else "Carregando figura…"
            setTextColor(Color.WHITE)
        }
        frame.addView(wait, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#88000000"))
        }
        fun btn(t: String, a: () -> Unit) = Button(this).apply {
            text = t
            isAllCaps = false
            textSize = 14f
            setOnClickListener { a() }
            row.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        btn("−") { zv.zoomBy(1f / 1.5f) }
        btn("+") { zv.zoomBy(1.5f) }
        btn("Ajustar") { zv.fit() }
        btn("Fechar") { dlg.dismiss() }
        frame.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        // a imagem fica abaixo da faixa de botões
        row.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) zv.topInset = b - t }
        var shownBmp: Bitmap? = null
        zv.longPressListener = { shownBmp?.let { askSaveImage(name, it) } }
        dlg.setContentView(frame)
        dlg.show()
        try {
            imgExec.execute {
                val bmp = try {
                    if (isPage) renderPdfPage(name.substring(8).toIntOrNull() ?: 0) else {
                    val e = if (isFile) null else (zip!!.getEntry(name) ?: throw IllegalStateException())
                    val open: () -> java.io.InputStream = {
                        if (isFile) java.io.FileInputStream(name) else zip!!.getInputStream(e)
                    }
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    open().use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
                    var sample = 1
                    while (o.outWidth / sample > 4096 || o.outHeight / sample > 4096 ||
                        (o.outWidth / sample).toLong() * (o.outHeight / sample) > 12_000_000L) sample *= 2
                    val o2 = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    open().use { android.graphics.BitmapFactory.decodeStream(it, null, o2) }
                    }
                } catch (_: Throwable) {
                    null
                }
                main.post {
                    if (!dlg.isShowing) return@post
                    wait.visibility = View.GONE
                    shownBmp = bmp
                    if (bmp != null) zv.setBitmap(bmp) else {
                        Toast.makeText(this, "Não foi possível ampliar a figura.", Toast.LENGTH_SHORT).show()
                        dlg.dismiss()
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---- salvar a imagem do visualizador (toque e segura) ----
    private class CreateImageDoc(private val pkg: () -> String?) : androidx.activity.result.contract.ActivityResultContract<Pair<String, String>, Uri?>() {
        override fun createIntent(context: Context, input: Pair<String, String>): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(input.first).putExtra(Intent.EXTRA_TITLE, input.second)
                .also { i -> pkg()?.let { i.setPackage(it) } }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == RESULT_OK) intent?.data else null
    }

    private var pendingSaveName: String? = null
    private var pendingSaveBmp: Bitmap? = null
    private val saveImageLauncher = registerForActivityResult(CreateImageDoc { mgrPkg }) { uri ->
        val name = pendingSaveName
        val bmp = pendingSaveBmp
        pendingSaveName = null
        pendingSaveBmp = null
        if (uri == null || name == null) return@registerForActivityResult
        imgExec.execute {
            val ok = try {
                contentResolver.openOutputStream(uri, "wt")?.use { out -> writeImageTo(name, bmp, out) } ?: false
            } catch (_: Throwable) {
                false
            }
            main.post { Toast.makeText(this, if (ok) "Imagem salva." else "Não foi possível salvar a imagem.", Toast.LENGTH_SHORT).show() }
        }
    }

    /** Extensão do arquivo original da figura quando dá para copiá-lo sem perder qualidade (JPG, PNG, WEBP, GIF); senão "png". */
    private fun imageSaveExt(name: String): String {
        if (name.startsWith("pdfpage:")) return "png"
        val e = name.substringAfterLast('.', "").lowercase()
        return if (e == "jpg" || e == "jpeg" || e == "png" || e == "webp" || e == "gif") (if (e == "jpeg") "jpg" else e) else "png"
    }

    private fun imageMime(ext: String) = when (ext) {
        "jpg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"; else -> "image/png"
    }

    /** Nome sugerido: "<documento> - figura <página>-<n>" (figura de PDF), "<documento> - <arquivo da figura>" (EPUB) ou "... página N". */
    private fun suggestImageName(name: String, ext: String): String {
        val doc = currentName.ifBlank { "imagem" }.replace(Regex("[\\/:*?\"<>|]"), " ").trim()
        val part = when {
            name.startsWith("pdfpage:") -> "página " + ((name.substring(8).toIntOrNull() ?: 0) + 1)
            name.startsWith("/") -> {
                val m = Regex("p(\\d+)_(?:s)?(\\d+)").find(name.substringAfterLast('/'))
                if (m != null) "figura pág ${m.groupValues[1].toInt() + 1}-${m.groupValues[2].toInt() + 1}"
                else "figura " + name.substringAfterLast('/').substringBeforeLast('.')
            }
            else -> "figura " + name.substringAfterLast('/').substringBeforeLast('.')
        }
        return "$doc - $part.$ext"
    }

    /** Figura de arquivo ou do EPUB em JPG/PNG/WEBP/GIF: copia o original (sem perda); senão grava o que está na tela em PNG. */
    private fun rawImageOk(name: String): Boolean {
        if (name.startsWith("pdfpage:")) return false
        val e = name.substringAfterLast('.', "").lowercase()
        return e == "jpg" || e == "jpeg" || e == "png" || e == "webp" || e == "gif"
    }

    private fun writeImageTo(name: String, bmp: Bitmap?, out: java.io.OutputStream): Boolean {
        if (rawImageOk(name)) {
            try {
                if (name.startsWith("/")) {
                    java.io.FileInputStream(name).use { it.copyTo(out) }
                    return true
                }
                val zip = epubZip
                val e = zip?.getEntry(name)
                if (zip != null && e != null) {
                    zip.getInputStream(e).use { it.copyTo(out) }
                    return true
                }
            } catch (_: Throwable) {
            }
        }
        val b = bmp ?: return false
        return b.compress(Bitmap.CompressFormat.PNG, 100, out)
    }

    /** Toque e segura na imagem do visualizador: "Salvar imagem como" (escolhe nome e pasta) ou "Cancelar". */
    private fun askSaveImage(name: String, bmp: Bitmap?) {
        val ext = if (rawImageOk(name)) imageSaveExt(name) else "png"
        val suggested = suggestImageName(name, ext)
        val dlg = AlertDialog.Builder(this)
            .setMessage("Imagem")
            .setPositiveButton("Salvar imagem como") { _, _ ->
                pendingSaveName = name
                pendingSaveBmp = bmp
                askManager("Salvar com", { Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(imageMime(ext)) }) { pkg ->
                    mgrPkg = pkg
                    try { saveImageLauncher.launch(Pair(imageMime(ext), suggested)) } catch (_: Throwable) {
                        mgrPkg = null
                        try { saveImageLauncher.launch(Pair(imageMime(ext), suggested)) } catch (_: Throwable) {
                            pendingSaveName = null
                            pendingSaveBmp = null
                            Toast.makeText(this, "Não foi possível abrir o gerenciador de arquivos.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .create()
        dlg.show()
    }

    /** Desenha uma página inteira do PDF (0 = primeira) em alta resolução, para ampliar no visualizador. */
    private fun renderPdfPage(idx: Int): Bitmap? {
        val uri = currentUri ?: return null
        val pfd = try { contentResolver.openFileDescriptor(uri, "r") } catch (_: Throwable) { null } ?: return null
        var r: PdfRenderer? = null
        try {
            r = PdfRenderer(pfd)
            if (idx < 0 || idx >= r.pageCount) return null
            val p = r.openPage(idx)
            try {
                if (p.width <= 0 || p.height <= 0) return null
                var w = 2400
                var h = (w.toLong() * p.height / p.width).toInt()
                while (w.toLong() * h > 16_000_000L) {
                    w = w * 9 / 10
                    h = (w.toLong() * p.height / p.width).toInt()
                }
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                b.eraseColor(Color.WHITE)
                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return b
            } finally {
                p.close()
            }
        } catch (_: Throwable) {
            return null
        } finally {
            try { r?.close() } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
        }
    }

    private fun closeRenderer() {
        synchronized(rendererLock) {
            try { renderer?.close() } catch (_: Throwable) {}
            try { renderFd?.close() } catch (_: Throwable) {}
            renderer = null
            renderFd = null
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    // ------------------------------------------------------------------ adaptador: refluxo

    private inner class LinkSpan(val id: Int) : ClickableSpan() {
        override fun onClick(widget: View) {
            openTarget(id, reflowTargets)
        }

        override fun updateDrawState(ds: TextPaint) {
            ds.color = if (night) Color.parseColor("#8FB4E8") else Color.parseColor("#1F3A5F")
            ds.isUnderlineText = true
        }
    }

    private inner class ReflowAdapter : RecyclerView.Adapter<ReflowAdapter.VH>() {

        inner class VH(
            val root: View, val label: TextView, val body: LinkTextView, val img: ImageView,
            val imgs: LinearLayout // figuras de uma página de PDF (Refluxo)
        ) :
            RecyclerView.ViewHolder(root)

        override fun getItemViewType(position: Int): Int = if (isBook) 1 else 0

        override fun onViewAttachedToWindow(holder: VH) {
            super.onViewAttachedToWindow(holder)
            // página que entra por troca de página: começa no topo, e não na posição em que a anterior estava
            if (resetPageTop) (holder.root as? ScrollView)?.scrollTo(0, 0)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val book = viewType == 1
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(if (book) 70 else 18)) // topo igual nos dois modos
            }
            val label = TextView(parent.context).apply {
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                alpha = 0.55f
            }
            val body = LinkTextView(parent.context).apply {
                typeface = Typeface.SERIF
                setLineSpacing(0f, 1.4f)
            }
            val img = ImageView(parent.context).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
            }
            val imgs = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            box.addView(label)
            box.addView(imgs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(
                img,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            box.addView(body)
            if (book) {
                // uma página por tela; se o texto for maior que a tela, rola na vertical dentro dela
                val sv = NoAutoScrollView(parent.context).apply {
                    flingPlan = { v, cur, start, max ->
                        if (inBottomZone && !inSideStrip) null
                        else planFling(v, cur, start, max, height, vertical = true, toLimit = inSideStrip)
                    }
                    isVerticalScrollBarEnabled = false
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                sv.addView(
                    box,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                return VH(sv, label, body, img, imgs)
            }
            box.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            return VH(box, label, body, img, imgs)
        }

        override fun getItemCount() = pages.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val fg = if (night) Color.parseColor("#D6D3CB") else Color.parseColor("#1B1B1B")
            val pt = pages[position]
            val content = if (!pt.loaded) "Carregando página…" else pt.text.ifBlank { "(página sem texto)" }

            h.label.setTextColor(fg)
            h.label.text = "— ${position + 1} —"

            // PDF (Refluxo): figuras da página, de cima para baixo, antes do texto
            val pdfImgs = if (pt.image != null && pt.image.startsWith("/")) pt.image.split('\n') else emptyList()
            h.imgs.removeAllViews()
            h.imgs.visibility = if (pdfImgs.isEmpty()) View.GONE else View.VISIBLE
            for (path in pdfImgs) {
                val iv = ImageView(h.root.context).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    maxHeight = (resources.displayMetrics.heightPixels * 0.6f).toInt()
                    tag = path
                    setOnClickListener {
                        lastImgTap = SystemClock.uptimeMillis()
                        showImageViewer(path)
                    }
                    // toque longo na figura: salvar a imagem
                    setOnLongClickListener {
                        lastImgTap = SystemClock.uptimeMillis()
                        askSaveImage(path, (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap)
                        true
                    }
                }
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = dp(8)
                h.imgs.addView(iv, lp)
                loadEpubImage(path) { bmp ->
                    if (iv.tag == path) {
                        iv.setImageBitmap(bmp)
                        // recorte de PDF escaneado: mostra no tamanho que tinha na página, sem ampliar além disso
                        if (bmp != null && path.contains("_s")) {
                            val avail = if (h.imgs.width > 0) h.imgs.width else resources.displayMetrics.widthPixels
                            val ob = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            try { android.graphics.BitmapFactory.decodeFile(path, ob) } catch (_: Throwable) {}
                            val realW = if (ob.outWidth > 0) ob.outWidth else bmp.width
                            val frac = (realW / 1500f * 1.12f).coerceIn(0.35f, 1f)
                            val l = iv.layoutParams as? LinearLayout.LayoutParams
                            if (l != null) {
                                l.width = (avail * frac).toInt()
                                l.gravity = android.view.Gravity.CENTER_HORIZONTAL
                                iv.layoutParams = l
                            }
                        }
                    }
                }
            }

            // EPUB: página com figura
            val imgName = if (pdfImgs.isEmpty()) pt.image else null
            if (imgName != null) {
                h.img.visibility = View.VISIBLE
                h.img.maxHeight = (resources.displayMetrics.heightPixels * (if (docIsComic) 0.95f else 0.85f)).toInt()
                h.img.tag = imgName
                h.img.setImageDrawable(null)
                loadEpubImage(imgName) { bmp -> if (h.img.tag == imgName) h.img.setImageBitmap(bmp) }
                h.img.setOnClickListener {
                    lastImgTap = SystemClock.uptimeMillis()
                    showImageViewer(imgName)
                }
                h.img.setOnLongClickListener {
                    lastImgTap = SystemClock.uptimeMillis()
                    askSaveImage(imgName, (h.img.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap)
                    true
                }
            } else {
                h.img.setOnClickListener(null)
                h.img.setOnLongClickListener(null)
                h.img.isClickable = false
                h.img.isLongClickable = false
                h.img.tag = null
                h.img.setImageDrawable(null)
                h.img.visibility = View.GONE
            }
            h.body.visibility = if (imgName != null && pt.text.isBlank()) View.GONE else View.VISIBLE

            // desliga a seleção antes de trocar o texto (evita falhas ao reciclar)
            h.body.setTextIsSelectable(false)
            h.body.setTextColor(fg)
            h.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            val hl = if (position == hlPage) hlRange(content) else null
            val styled = docIsDocx && docxOriginal && pt.loaded && pt.fmts.isNotEmpty()
            if (pt.spans.isEmpty() && hl == null && !styled) {
                h.body.text = content
            } else {
                val ss = SpannableString(content)
                if (styled) {
                    for (f in pt.fmts) {
                        if (f.start < 0 || f.end <= f.start || f.end > content.length) continue
                        val whats: List<Any> = when (f.kind) {
                            0 -> listOf(android.text.style.StyleSpan(android.graphics.Typeface.BOLD))
                            1 -> listOf(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC))
                            2 -> listOf(android.text.style.UnderlineSpan())
                            3 -> listOf(android.text.style.RelativeSizeSpan(f.value))
                            4 -> listOf(android.text.style.AlignmentSpan.Standard(android.text.Layout.Alignment.ALIGN_CENTER))
                            // ODT: comentário = fonte monoespaçada roxa; inserção = azul sublinhado; apagado = vermelho riscado
                            6 -> listOf(
                                android.text.style.TypefaceSpan("monospace"),
                                ForegroundColorSpan(Color.parseColor("#9A62D8")),
                                android.text.style.RelativeSizeSpan(0.92f)
                            )
                            7 -> listOf(ForegroundColorSpan(Color.parseColor("#2F86D6")), android.text.style.UnderlineSpan())
                            8 -> listOf(ForegroundColorSpan(Color.parseColor("#D8483B")), android.text.style.StrikethroughSpan())
                            else -> listOf(android.text.style.AlignmentSpan.Standard(android.text.Layout.Alignment.ALIGN_OPPOSITE))
                        }
                        for (what in whats) ss.setSpan(what, f.start, f.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                for (s in pt.spans) {
                    if (s.start >= 0 && s.end > s.start && s.end <= content.length) {
                        ss.setSpan(LinkSpan(s.id), s.start, s.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                if (hl != null) {
                    ss.setSpan(
                        BackgroundColorSpan(Color.argb(200, 255, 214, 0)),
                        hl.first, hl.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    ss.setSpan(
                        ForegroundColorSpan(Color.BLACK),
                        hl.first, hl.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                h.body.text = ss
            }
            h.body.setTextIsSelectable(true)
            h.body.onLongPressNoSelection = {
                val p = h.bindingAdapterPosition
                if (p >= 0) showTextDialog(p)
            }
        }

        /** Usado durante a pinça: muda o tamanho do texto sem recarregar a lista. */
        fun applyTextSizeToVisible() {
            for (i in 0 until list.childCount) {
                val vh = list.getChildViewHolder(list.getChildAt(i)) as? VH ?: continue
                vh.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            }
        }
    }

    // ------------------------------------------------------------------ adaptador: original

    private inner class ImageAdapter : RecyclerView.Adapter<ImageAdapter.ImgVH>() {

        inner class ImgVH(val root: View, val img: PageImageView) : RecyclerView.ViewHolder(root) {
            @Volatile
            var boundPos = -1
            @Volatile var wantKey = "" // desenho pedido por último (os pedidos antigos são descartados)
        }

        override fun getItemViewType(position: Int): Int = if (fullPageItems) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ImgVH {
            val img = PageImageView(parent.context).apply { scaleType = ImageView.ScaleType.FIT_XY }
            val rootView: View
            if (viewType == 1) {
                // uma página por tela; com zoom, rola na vertical dentro dela
                val wrapper = FrameLayout(parent.context)
                wrapper.addView(img, FrameLayout.LayoutParams(dp(100), dp(100)))
                val sv = PageScrollView(parent.context).apply {
                    flingPlan = { v, cur, start, max ->
                        if (inBottomZone && !inSideStrip) null
                        else planFling(v, cur, start, max, height, vertical = true, toLimit = inSideStrip)
                    }
                    isFillViewport = true
                    isVerticalScrollBarEnabled = false
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                sv.addView(
                    wrapper,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                rootView = sv
            } else {
                img.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(100))
                rootView = img
            }
            val holder = ImgVH(rootView, img)

            // toque sobre uma área de link (índice clicável)
            val gd = GestureDetector(img.context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: MotionEvent) {
                    startSelection(holder, e.x, e.y)
                }

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (selA >= 0) clearSelection() // toque fora tira a marcação
                    val pos = holder.boundPos
                    if (pos < 0 || pos >= sizes.size) return false
                    val info = pageInfo[pos] ?: return false
                    val w = img.width
                    val h = img.height
                    if (w == 0 || h == 0) return false
                    val px = e.x / w * sizes[pos][0]
                    val py = e.y / h * sizes[pos][1]
                    for (l in info.links) {
                        if (px >= l.x0 - 4f && px <= l.x1 + 4f && py >= l.y0 - 4f && py <= l.y1 + 4f) {
                            openTarget(l.id, info.targets)
                            return true
                        }
                    }
                    return false
                }
            })
            img.isClickable = true
            img.setOnTouchListener { _, e ->
                gd.onTouchEvent(e)
                if (selDragging && selHolder === holder) {
                    when (e.actionMasked) {
                        MotionEvent.ACTION_MOVE -> dragSelection(holder, e.x, e.y)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endDrag()
                    }
                    true
                } else {
                    false
                }
            }
            return holder
        }

        override fun getItemCount() = sizes.size

        override fun onBindViewHolder(h: ImgVH, position: Int) {
            val sz = sizes[position]
            val screenW = resources.displayMetrics.widthPixels
            val displayW: Int
            val displayH: Int

            // zoom < 1: as páginas aparecem em tamanho proporcional ao real (a maior página do arquivo serve de referência)
            val rel = zoom < 1f && !docIsComic
            if (rel) {
                var mw = 1
                var mh = 1
                for (q in sizes) {
                    if (q[0] > mw) mw = q[0]
                    if (q[1] > mh) mh = q[1]
                }
                refUsedW = mw
                refUsedH = mh
            }
            if (fullPageItems) {
                // a página inteira cabe na tela (zoom 1x); o zoom multiplica esse tamanho
                val viewH = if (list.height > 0) list.height else resources.displayMetrics.heightPixels
                val fit = if (rel) minOf(screenW.toFloat() / refUsedW, viewH.toFloat() / refUsedH)
                else minOf(screenW.toFloat() / sz[0], viewH.toFloat() / sz[1])
                displayW = (sz[0] * fit * zoom).toInt().coerceAtLeast(1)
                displayH = (sz[1] * fit * zoom).toInt().coerceAtLeast(1)
                val vGrav = if (displayH < viewH) Gravity.CENTER_VERTICAL else Gravity.TOP
                h.img.layoutParams =
                    FrameLayout.LayoutParams(displayW, displayH, Gravity.CENTER_HORIZONTAL or vGrav)
            } else {
                val (vw, vh) = verticalPageSize(sz)
                displayW = vw
                displayH = vh
                // página mais estreita que a lista (zoom < 1 ou tela deitada): fica centralizada
                val lp = if (zoom < 1f || displayW != listWidth) RecyclerView.LayoutParams(displayW, displayH).also {
                    it.leftMargin = (listWidth - displayW) / 2
                } else RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, displayH)
                lp.bottomMargin = dp(6)
                h.img.layoutParams = lp
            }

            h.img.colorFilter = if (night) invertFilter else null
            h.img.setBackgroundColor(if (night) Color.parseColor("#1A1A1A") else Color.WHITE)
            h.img.setImageBitmap(oldBitmap(position))
            h.boundPos = position
            h.img.setTile(null, 0, 0, null, "") // o pedaço nítido antigo não vale mais

            // marcação de texto e links desta página
            h.img.pageW = sz[0].toFloat()
            h.img.pageH = sz[1].toFloat()
            if (position == selPage) {
                selHolder = h
                h.img.selRects = selectionRects()
            } else {
                h.img.selRects = emptyList()
            }
            requestLinks(position)

            if (docIsComic) {
                bindComic(h, position, displayW, sz)
                return
            }
            val r = renderer ?: return
            // limita o bitmap para não estourar a memória em telas grandes com zoom
            var renderW = minOf(displayW, RENDER_MAX_W)
            // páginas altas: reduz a largura para o bitmap não passar do limite de memória do desenho
            if (renderW.toLong() * renderW * sz[1] / sz[0] > RENDER_MAX_PIXELS) {
                renderW = Math.sqrt(RENDER_MAX_PIXELS.toDouble() * sz[0] / sz[1]).toInt().coerceAtLeast(1)
            }
            val renderH = (renderW.toLong() * sz[1] / sz[0]).toInt().coerceAtLeast(1)
            val key = "$position|$renderW"
            h.wantKey = key
            val hit = bmpCache.get(key)
            if (hit != null) {
                h.img.setImageBitmap(hit)
                scheduleTiles()
                return
            }

            renderExec.execute {
                if (h.boundPos != position || h.wantKey != key) return@execute
                var bmp: Bitmap? = null
                synchronized(rendererLock) {
                    val rr = renderer
                    if (rr == null || rr !== r) return@execute
                    try {
                        val page = rr.openPage(position)
                        val b = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE)
                        page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        page.close()
                        bmp = b
                    } catch (_: Throwable) {
                    }
                }
                val done = bmp ?: return@execute
                bmpCache.put(key, done)
                main.post {
                    if (h.boundPos == position) {
                        h.img.setImageBitmap(done)
                        scheduleTiles()
                    }
                }
            }
        }

        /** Quadrinhos: lê a imagem do arquivo já reduzida para a largura que aparece na tela. */
        private fun bindComic(h: ImgVH, position: Int, displayW: Int, sz: IntArray) {
            var renderW = minOf(displayW, RENDER_MAX_W).coerceAtLeast(1)
            if (renderW.toLong() * renderW * sz[1] / sz[0] > RENDER_MAX_PIXELS) {
                renderW = Math.sqrt(RENDER_MAX_PIXELS.toDouble() * sz[0] / sz[1]).toInt().coerceAtLeast(1)
            }
            val key = "$position|$renderW"
            h.wantKey = key
            val hit = bmpCache.get(key)
            if (hit != null) {
                h.img.setImageBitmap(hit)
                if (docIsImage) scheduleTiles()
                return
            }
            val cf = comicFiles.getOrNull(position)
            val zip = epubZip
            if (cf == null && zip == null) return
            val name = if (cf != null) "" else (comicNames.getOrNull(position) ?: return)
            val srcW = sz[0]
            renderExec.execute {
                if (h.boundPos != position || h.wantKey != key) return@execute
                val bmp = try {
                    var sample = 1
                    while (srcW / (sample * 2) >= renderW) sample *= 2
                    val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    if (cf != null && docIsImage) {
                        ImageFiles.decodeSized(cf, renderW, sz)
                    } else if (cf != null) {
                        android.graphics.BitmapFactory.decodeFile(cf.path, o)
                    } else {
                        val e = zip!!.getEntry(name) ?: throw IllegalStateException()
                        zip.getInputStream(e).use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
                    }
                } catch (_: Throwable) {
                    null
                }
                val done = bmp
                if (done == null) {
                    if (docIsImage && !imgErrShown) {
                        imgErrShown = true
                        val msg = ImageFiles.lastError
                        main.post { Toast.makeText(this@MainActivity, "Não foi possível desenhar a foto: $msg", Toast.LENGTH_LONG).show() }
                    }
                    return@execute
                }
                bmpCache.put(key, done)
                main.post {
                    if (h.boundPos == position) {
                        h.img.setImageBitmap(done)
                        if (docIsImage) scheduleTiles()
                    }
                }
            }
        }

        override fun onViewRecycled(h: ImgVH) {
            h.boundPos = -1
            h.img.selRects = emptyList()
            h.img.setTile(null, 0, 0, null, "")
            h.img.setImageBitmap(null)
        }
    }
}
