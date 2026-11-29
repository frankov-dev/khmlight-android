package com.frankov_dev.khmlight.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.frankov_dev.khmlight.R
import com.frankov_dev.khmlight.data.DaySchedule
import com.frankov_dev.khmlight.data.SavedLocation
import com.frankov_dev.khmlight.ui.adapters.QueueCardAdapter
import com.frankov_dev.khmlight.util.TimeUtils
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

class HistoryDayBottomSheet : BottomSheetDialogFragment() {

    var daySchedule: DaySchedule? = null
    var savedLocations: List<SavedLocation> = emptyList()
    var filterQueueId: String? = null

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.bottom_sheet_history_day, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val vm = runCatching {
            ViewModelProvider(requireActivity())[MainViewModel::class.java]
        }.getOrNull()
        val argDate = arguments?.getString(ARG_DATE)
        val resolvedFilterQueueId = filterQueueId ?: arguments?.getString(ARG_FILTER_QUEUE_ID)
        val day = daySchedule
            ?: (if (argDate != null) vm?.uiState?.value?.feed?.schedules?.get(argDate) else null)
            ?: run {
                view.post { if (isAdded) dismissAllowingStateLoss() }
                return
            }
        val locations = savedLocations.ifEmpty {
            vm?.uiState?.value?.savedLocations.orEmpty()
        }

        val tvTitle = view.findViewById<TextView>(R.id.tvSheetDateTitle)
        val tvMsg = view.findViewById<TextView>(R.id.tvSheetMessage)
        val rv = view.findViewById<RecyclerView>(R.id.rvSheetQueues)

        fun resolveQueues(targetDay: DaySchedule) = if (!resolvedFilterQueueId.isNullOrBlank()) {
            listOfNotNull(targetDay.queues[resolvedFilterQueueId])
                .ifEmpty { targetDay.queues.values.toList() }
        } else {
            targetDay.queues.values.toList()
        }

        val initialQueues = resolveQueues(day)
        val screenH = resources.displayMetrics.heightPixels
        val density = resources.displayMetrics.density
        rv.layoutParams = rv.layoutParams.apply {
            height = if (initialQueues.size <= 2) {
                ViewGroup.LayoutParams.WRAP_CONTENT
            } else {
                (screenH * 0.64f).toInt().coerceAtLeast((200 * density).toInt())
            }
        }

        tvTitle.text = TimeUtils.formatDateHeading(day.date)
        if (!day.operationalMessage.isNullOrBlank()) {
            tvMsg.visibility = View.VISIBLE
            tvMsg.text = day.operationalMessage
        } else {
            tvMsg.visibility = View.GONE
        }

        val adapter = QueueCardAdapter(
            onRevisionBadgeClicked = { date, diff ->
                dismiss()
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    bundleOf(
                        RESULT_DATE_KEY to date,
                        RESULT_QUEUE_ID to diff.queueId
                    )
                )
            }
        )
        rv.layoutManager = LinearLayoutManager(requireContext())
        rv.adapter = adapter

        val isToday = TimeUtils.isToday(day.date)
        val nowMin = if (isToday) TimeUtils.currentMinuteOfDay() else null
        adapter.submitData(
            queues = initialQueues,
            savedLocations = locations,
            isToday = isToday,
            currentMinute = nowMin,
            daySchedule = day
        )

        if (vm != null && day.revisionCount > 1 && !day.revisionsLoaded && day.previousSchedules.isEmpty()) {
            var appliedFullRevisions = false
            vm.ensureDayRevisionsLoaded(day.date)
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    vm.uiState.collect { state ->
                        if (appliedFullRevisions) return@collect
                        val updatedDay = state.feed?.schedules?.get(day.date) ?: return@collect
                        if (updatedDay.revisionsLoaded || updatedDay.previousSchedules.isNotEmpty()) {
                            appliedFullRevisions = true
                            daySchedule = updatedDay
                            val currentNow = if (TimeUtils.isToday(updatedDay.date)) {
                                TimeUtils.currentMinuteOfDay()
                            } else {
                                null
                            }
                            adapter.submitData(
                                queues = resolveQueues(updatedDay),
                                savedLocations = state.savedLocations.ifEmpty { locations },
                                isToday = TimeUtils.isToday(updatedDay.date),
                                currentMinute = currentNow,
                                daySchedule = updatedDay
                            )
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val REQUEST_KEY = "req_history_day_sheet"
        const val RESULT_DATE_KEY = "result_date_key"
        const val RESULT_QUEUE_ID = "result_queue_id"
        private const val ARG_DATE = "arg_date"
        private const val ARG_FILTER_QUEUE_ID = "arg_filter_queue_id"

        fun newInstance(
            day: DaySchedule,
            savedLocations: List<SavedLocation>,
            filterQueueId: String? = null
        ): HistoryDayBottomSheet {
            return HistoryDayBottomSheet().apply {
                this.daySchedule = day
                this.savedLocations = savedLocations
                this.filterQueueId = filterQueueId
                arguments = bundleOf(
                    ARG_DATE to day.date,
                    ARG_FILTER_QUEUE_ID to filterQueueId
                )
            }
        }
    }
}
