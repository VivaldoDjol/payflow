/** @typedef {{time: string, hop: string, from: string, to: string, message: string}} TraceEntry */
/** @typedef {{id: number, status: string, events: TraceEntry[]}} OrderProgress */

const element = id => document.getElementById(id);
const choices = document.querySelectorAll('[data-scenario]');
const runs = new Map();
const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)');
let csrfToken;
let active;
let pollTimer;
let replayTimer;
let cursor = 0;
let playback = 'playing';

function updateButtons(busy) {
    for (const button of choices) {
        const scenario = button.dataset.scenario;
        const selected = active?.scenario === scenario;
        const action = runs.has(scenario) ? 'View' : 'Run';
        button.textContent = action + (scenario === 'FAILURE' ? ' failure' : ' success');
        button.disabled = busy || selected;
        button.setAttribute('aria-pressed', String(selected));
    }
    element('retry').disabled = busy || !active;
}

function clearSession() {
    clearTimeout(pollTimer);
    clearTimeout(replayTimer);
    active = undefined;
    csrfToken = undefined;
    runs.clear();
    element('order').hidden = true;
    element('progress').hidden = true;
    element('preview').hidden = false;
    element('hint').hidden = false;
    element('message').textContent = 'Your session expired. Choose a scenario to start again.';
    updateButtons(false);
}

async function submit(scenario) {
    if (!csrfToken) {
        const session = await fetch('/demo/session', {cache: 'no-store'});
        if (!session.ok) throw new Error('Could not start the demo. Please try again.');
        csrfToken = await session.text();
    }
    const started = performance.now();
    const response = await fetch('/demo/order?scenario=' + scenario, {
        method: 'POST',
        headers: {'X-CSRF-TOKEN': csrfToken}
    });
    if (response.status === 403) {
        clearSession();
        return;
    }
    if (response.status === 429) throw new Error('The demo is busy. Try again in a moment.');
    if (!response.ok) throw new Error('Could not submit the order. Please try again.');
    const order = await response.json();
    return {scenario, id: order.id, status: order.status, milliseconds: Math.round(performance.now() - started)};
}

async function chooseScenario(scenario) {
    updateButtons(true);
    element('message').textContent = 'Opening checkout…';
    try {
        const run = runs.get(scenario) ?? await submit(scenario);
        if (!run) return;
        runs.set(scenario, run);
        clearTimeout(pollTimer);
        clearTimeout(replayTimer);
        replayTimer = undefined;
        active = {...run, events: []};
        cursor = 0;
        playback = reducedMotion.matches ? 'live' : 'playing';
        element('hint').hidden = true;
        element('order').hidden = false;
        element('original').textContent = '#' + run.id;
        element('receipt').textContent = run.status + ' · ' + run.milliseconds + ' ms';
        element('comparison').textContent = 'Resend the same checkout request to test duplicate handling.';
        element('message').textContent = '';
        element('preview').hidden = true;
        element('progress').hidden = false;
        element('journey').hidden = true;
        element('events').replaceChildren();
        updateSummary(run.status, []);
        // Keep checkout controls available while the worker reports progress.
        void watchProgress(active);
    } catch (error) {
        element('message').textContent = error.message;
    } finally {
        updateButtons(false);
    }
}

async function retryCheckout() {
    const run = active;
    updateButtons(true);
    element('message').textContent = '';
    try {
        const repeated = await submit(run.scenario);
        if (!repeated || active !== run) return;
        element('comparison').textContent = repeated.id === run.id
            ? 'PayFlow returned order #' + repeated.id + ' again. The same key prevents a second order.'
            : 'The retry returned a different order ID (#' + repeated.id + ').';
    } catch (error) {
        element('message').textContent = error.message;
    } finally {
        updateButtons(false);
    }
}

/**
 * @param {string} status
 * @param {TraceEntry[]} events
 */
function updateSummary(status, events) {
    const latest = events.at(-1);
    const count = hop => events.filter(entry => entry.hop === hop).length;
    element('attempts').textContent = String(count('ATTEMPT'));
    element('errors').textContent = String(count('ERROR'));
    element('deliveries').textContent = String(count('REDELIVERED'));
    element('status').textContent = status;
    element('status').dataset.state = status;
    let explanation = 'Checkout has an order ID. The worker handles payment in the background.';
    if (status === 'PAID') {
        explanation = 'The gateway approved the payment. The worker saved the result in PostgreSQL.';
    } else if (status === 'FAILED') {
        explanation = 'The gateway stayed unavailable. The worker used up its retries and saved the order as failed.';
    } else if (latest?.hop === 'DELAYED') {
        explanation = latest.message;
    } else if (count('ERROR') > 0) {
        explanation = 'The gateway is unavailable. The worker is retrying the same payment.';
    }
    element('outcome').textContent = explanation;
}

function showPollError(message) {
    element('poll-error').textContent = message;
    element('refresh').hidden = false;
}

async function watchProgress(run, pollsLeft = 80) {
    element('refresh').hidden = true;
    element('poll-error').textContent = '';
    try {
        const response = await fetch('/demo/progress?scenario=' + run.scenario, {cache: 'no-store'});
        if (active !== run) return;
        if (response.status === 404) {
            clearSession();
            return;
        }
        if (!response.ok) {
            showPollError('Could not read the latest order status.');
            return;
        }
        /** @type {OrderProgress} */
        const data = await response.json();
        if (active !== run) return;
        if (data.id !== run.id) {
            clearSession();
            return;
        }
        updateSummary(data.status, data.events);
        if (data.events.length > run.events.length) {
            appendHistory(data.events.slice(run.events.length));
            run.events = data.events;
            element('journey').hidden = false;
            renderHop();
        }
        const complete = data.status === 'PAID' || data.status === 'FAILED';
        if (complete && data.events.at(-1)?.hop === 'COMMITTED') return;
        if (pollsLeft > 1) {
            pollTimer = setTimeout(() => watchProgress(run, pollsLeft - 1), 750);
        } else {
            element('refresh').hidden = false;
        }
    } catch (error) {
        if (active !== run) return;
        showPollError(error.message);
    }
}

function showTime(node, timestamp) {
    node.dateTime = timestamp;
    node.textContent = new Date(timestamp).toISOString().slice(11, 23) + ' UTC';
}

function appendHistory(entries) {
    const list = element('events');
    for (const entry of entries) {
        const index = list.childElementCount;
        const item = document.createElement('li');
        const button = document.createElement('button');
        const time = document.createElement('time');
        showTime(time, entry.time);
        button.append(time, entry.from + ' → ' + entry.to + ' · ' + entry.message);
        button.addEventListener('click', () => seek(index));
        item.append(button);
        list.append(item);
    }
}

function seek(index, mode = 'paused') {
    clearTimeout(replayTimer);
    replayTimer = undefined;
    cursor = index;
    playback = mode;
    renderHop();
}

function renderHop() {
    const events = active.events;
    const last = events.length - 1;
    if (playback === 'live') cursor = last;
    const entry = events[cursor];
    element('hop-count').textContent = 'Hop ' + (cursor + 1) + ' of ' + events.length;
    element('hop-from').textContent = entry.from;
    element('hop-to').textContent = entry.to;
    element('hop-caption').textContent = entry.message;
    showTime(element('hop-time'), entry.time);
    const tone = {ERROR: 'error', DELAYED: 'waiting', REDELIVERED: 'waiting'};
    document.querySelector('.route').dataset.tone = tone[entry.hop] ?? '';
    document.querySelector('#events [aria-current]')?.removeAttribute('aria-current');
    element('events').children[cursor].querySelector('button').setAttribute('aria-current', 'step');
    element('previous').disabled = cursor === 0;
    element('next').disabled = cursor === last;
    element('latest').disabled = playback === 'live';
    element('play').textContent = playback === 'playing' ? 'Pause replay' : 'Play from here';
    if (cursor === last) element('play').textContent = 'Replay route';
    if (playback === 'playing' && cursor < last && replayTimer === undefined) {
        const interval = active.scenario === 'FAILURE' ? 650 : 1250;
        replayTimer = setTimeout(() => seek(cursor + 1, 'playing'), interval);
    }
}

for (const button of choices) {
    button.addEventListener('click', () => chooseScenario(button.dataset.scenario));
}
element('retry').addEventListener('click', retryCheckout);
element('refresh').addEventListener('click', () => watchProgress(active));
element('previous').addEventListener('click', () => seek(cursor - 1));
element('next').addEventListener('click', () => seek(cursor + 1));
element('latest').addEventListener('click', () => seek(active.events.length - 1, 'live'));
element('play').addEventListener('click', () => {
    if (cursor === active.events.length - 1) seek(0, 'playing');
    else seek(cursor, playback === 'playing' ? 'paused' : 'playing');
});
