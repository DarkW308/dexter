package com.aistudio.dexter.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.aistudio.dexter.DexterApp
import com.aistudio.dexter.data.repository.DexterRepository
import com.aistudio.dexter.ui.screens.SegmentDetailScreen
import com.aistudio.dexter.ui.theme.DexterTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SegmentDetailActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SEGMENT_NUMBER = "extra_segment_number"
    }

    private lateinit var repository: DexterRepository
    private var segmentNumber: Int = 2
    private val dataRevisionState = MutableStateFlow(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        repository = (application as DexterApp).repository
        segmentNumber = intent.getIntExtra(EXTRA_SEGMENT_NUMBER, 2)
        when (segmentNumber) {
            1 -> {
                startActivity(Intent(this, TasksActivity::class.java))
                finish()
                return
            }
            4 -> {
                startActivity(Intent(this, FinanceActivity::class.java))
                finish()
                return
            }
            5 -> {
                startActivity(Intent(this, JournalActivity::class.java))
                finish()
                return
            }
        }

        lifecycleScope.launch {
            DexterRepository.dataRevision.collectLatest { rev ->
                dataRevisionState.value = rev
            }
        }

        setContent {
            DexterTheme {
                val externalRev by dataRevisionState.collectAsState()
                SegmentDetailScreen(
                    segmentNumber = segmentNumber,
                    repository = repository,
                    externalRevision = externalRev,
                    onBack = { finish() },
                    onOpenTasks = { startActivity(Intent(this, TasksActivity::class.java)) },
                    onOpenFinance = { startActivity(Intent(this, FinanceActivity::class.java)) },
                    onOpenJournal = { startActivity(Intent(this, JournalActivity::class.java)) }
                )
            }
        }
    }
}
