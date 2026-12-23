package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.net.Bambu
import app.orcamobile.net.BambuJob
import app.orcamobile.net.Feed
import app.orcamobile.net.Need
import app.orcamobile.net.Side
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The plate can't go to the printer as it is, whatever the printer says. */
internal class OtherPlate(why: String) : Exception(why)

/** What a print on a Bambu Lab printer is started with, while it is being decided: a spool for each filament, and what the printer does first. */
class BambuPlan private constructor(private val slots: Int, val needs: List<Need>, val feeds: List<Feed>, val sliced: String, val model: String?, options: BambuJob) {
    private val chosen = mutableStateMapOf<Int, Feed>().apply { putAll(Bambu.match(needs, feeds)) }
    var level by mutableStateOf(options.level)
    var flow by mutableStateOf(options.flow)
    var timelapse by mutableStateOf(options.timelapse)

    fun feed(n: Need): Feed? = chosen[n.slot]
    fun choose(n: Need, f: Feed) { chosen[n.slot] = f }
    /** The printer says which nozzle each of its boxes feeds. */
    val sided: Boolean = feeds.any { !it.holder && it.side != null }
    val complete: Boolean get() = needs.all { chosen[it.slot] != null }
    /** The plate was sliced for another model than the one that answers. */
    val stranger: Boolean get() = model != null && sliced.isNotEmpty() && !sliced.equals("Bambu Lab $model", true)

    fun job() = BambuJob(List(maxOf(slots, (needs.maxOfOrNull { it.slot } ?: 0) + 1)) { chosen[it] }, level, flow, timelapse)
    fun keep(s: AppState) { s.bambuOptions = job().copy(feeds = emptyList()) }

    companion object {
        suspend fun of(s: AppState): BambuPlan {
            if (s.gcodeFile?.let { Bambu.shellOf(it).exists() } != true) throw OtherPlate("This plate wasn't sliced for a Bambu Lab printer, and yours takes no other. Choose it as the printer, then slice the plate again.")
            val printer = Bambu(s.host)
            val feeds = withContext(Dispatchers.IO) { printer.feeds() }
            return BambuPlan(s.slots.size, s.needs(), feeds, s.printerModel, printer.model, s.bambuOptions)
        }
    }
}

@Composable
internal fun BambuChoices(plan: BambuPlan) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    if (plan.stranger) Warning("The plate was sliced for the ${plan.sliced}, and the printer that answers is a Bambu Lab ${plan.model}.")
    Text("Filament", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleSmall)
    for (n in plan.needs) {
        var open by remember { mutableStateOf(false) }
        val feed = plan.feed(n)
        Box(Modifier.padding(top = 6.dp)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.DropdownList, onClickLabel = "Choose a spool") { open = true }.heightIn(min = 52.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SpoolDot(n.color, loaded = true, size = 26.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("${n.slot + 1} · ${n.material.ifEmpty { "Filament" }}" + if (plan.sided) Side.name(n.nozzle).let { if (it.isEmpty()) "" else " · $it nozzle" } else "", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (feed == null) "Choose a spool" else "from ${name(feed)}", style = MaterialTheme.typography.bodySmall, color = if (feed == null) MaterialTheme.colorScheme.error else quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (feed != null) SpoolDot(feed.color, loaded = feed.material.isNotEmpty(), size = 26.dp)
                Icon(Icons.Outlined.ArrowDropDown, null)
            }
            DropdownMenu(open, { open = false }) {
                for (f in plan.feeds.filter { it.reaches(n.nozzle) }) DropdownMenuItem(
                    text = { Text(name(f)) }, leadingIcon = { SpoolDot(f.color, loaded = f.material.isNotEmpty(), size = 22.dp) },
                    onClick = { plan.choose(n, f); open = false })
            }
        }
        if (feed != null && feed.material.isNotEmpty() && n.material.isNotEmpty() && !feed.material.equals(n.material, true)) Warning("The plate was sliced for ${n.material}, and ${feed.label} holds ${feed.material}.")
        else if (feed != null && feed.material.isEmpty()) Text("The printer doesn't say what is on the holder. Make sure it is ${n.material.ifEmpty { "the right filament" }}.", style = MaterialTheme.typography.bodySmall, color = quiet)
    }
    Text("Before the print", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleSmall)
    Option("Level the bed", plan.level) { plan.level = it }
    Option("Calibrate the flow", plan.flow) { plan.flow = it }
    Option("Record a timelapse", plan.timelapse) { plan.timelapse = it }
}

private fun name(f: Feed) = if (f.material.isEmpty()) f.label else "${f.label} · ${f.material}"

@Composable
private fun Warning(text: String) {
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.WarningAmber, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Option(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).toggleable(on, role = Role.Switch, onValueChange = onChange).heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(on, null)
    }
}
