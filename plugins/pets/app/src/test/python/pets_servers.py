"""Run after building AetherLib, Pets and Economy. Uses a new SpectraMC sandbox per server."""
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
from contextlib import closing
import subprocess
import sys
import time
import urllib.request

WORKSPACE = Path(__file__).resolve().parents[7]
SPECTRA = WORKSPACE / 'SpectraMC'
AETHER = WORKSPACE / 'Aether'


def call(route, **fields):
    request = urllib.request.Request(
        f'http://127.0.0.1:{port}/rpc/{route}', json.dumps(fields).encode(),
        {'Content-Type': 'application/json'})
    with urllib.request.urlopen(request, timeout=145) as response:
        result = json.load(response)
    if not result.get('ok'):
        raise RuntimeError(str(result)[:600])
    return result


def exercise(server, core):
    def wait(ticks=23):
        call('server/wait-ticks', serverId=server, ticks=ticks)

    def console(command):
        call('server/cmd', serverId=server, command=command)
        wait()

    def setup(name='PetsTester', **kwargs):
        return call('server/player', serverId=server, action='setup', name=name, **kwargs)

    def inspect():
        return call('server/player', serverId=server, action='inspect', name='PetsTester')['inventory']

    def helmet():
        return sum(1 for i in inspect() if i['material'] == 'DIAMOND_HELMET')

    def cmd(command, bot=0):
        call('bot/cmd', command='apets ' + command, botId=bots[bot])
        wait(50 if command == 'reload' else 23)
        state = call('bot/snapshot', botId=bots[bot])['snapshot']
        assert state['connected'], state['disconnect_reason']
        return [row['text'] for row in state['recent_chat']][-7:]

    def status():
        lines = cmd('status')
        counts = sorted(int(line.split('viewers=')[1]) for line in lines if 'viewers=' in line)
        print(core, 'observers', counts, flush=True)
        return counts, lines

    bots = [call('bot/spawn', serverId=server, name=name)['botId'] for name in ('PetsTester', 'PetsGuest')]
    wait()
    console('op PetsTester')
    setup(grantPerms=['aethereco.pay', 'aetherpets.admin', 'aetherpets.pet.baby_wolf', 'aetherpets.pet.alex'])
    assert status()[0] == [2, 2]
    console('effect give PetsTester minecraft:invisibility 60 0 true')
    cmd('set baby_wolf')
    assert status()[0] == [0, 2]
    console('effect clear PetsTester minecraft:invisibility')
    assert status()[0] == [2, 2]
    cmd('hideothers on', 1)
    cmd('mode left')
    cmd('rename clear')
    cmd('hide')
    cmd('show')
    cmd('action test item_display display_gyro')
    cmd('action stop')
    cmd('action test wolf')
    cmd('action stop')
    counts, lines = status()
    assert counts == [1, 2] and any('/baby_wolf' in line and 'PERCHED' in line for line in lines), lines
    folder = (SPECTRA / '.sandboxes' / server / 'plugins' / 'AetherPets').resolve()
    assert folder.is_relative_to((SPECTRA / '.sandboxes').resolve()) and server.startswith('srv-')
    config = folder / 'config.yml'
    saved = config.read_text(encoding='utf-8')
    try:
        config.write_text(saved.replace('default-pet: "allay"', 'default-pet: "missing"'), encoding='utf-8')
        cmd('reload')
        assert any('revision=1 ' in line for line in status()[1])
        config.write_text(saved.replace('equip-mode: COSMETIC', 'equip-mode: PHYSICAL'), encoding='utf-8')
        cmd('reload')
        assert any('revision=3 ' in line for line in status()[1])
        cmd('set alex')
        console('attribute PetsTester minecraft:scale base set 1.2')
        setup(clearInventory=True, giveItem={'slot': 0, 'material': 'DIAMOND_HELMET'})
        assert helmet() == 1
        lines = cmd('equip hand helmet')
        assert helmet() == 0, lines
        cmd('equip clear helmt')
        assert helmet() == 0
        config.write_text(saved.replace('equip-enabled: true', 'equip-enabled: false'), encoding='utf-8')
        cmd('reload')
        cmd('set baby_wolf')
        lines = cmd('equip recover alex')
        assert helmet() == 1, lines
        cmd('equip claim')
        assert helmet() == 1
        cmd('save')
    finally:
        config.write_text(saved, encoding='utf-8')
    console('gamemode creative PetsGuest')
    setup(name='PetsGuest', teleport={'world': 'world', 'x': 1024.5, 'y': 2, 'z': 0.5})
    wait()
    cmd('admin hide PetsGuest')
    assert status()[0] == [1]
    cmd('admin show PetsGuest')
    assert status()[0] == [1, 1]
    call('bot/cmd', command='pay PetsGuest 10', botId=bots[0])
    wait(50)
    database = folder.parent / 'AetherEconomy' / 'economy.db'
    with closing(sqlite3.connect(database.as_uri() + '?mode=ro', uri=True)) as ledger:
        changes = ledger.execute(
            'SELECT delta_minor, balance_after FROM aethereco_ledger ORDER BY delta_minor'
        ).fetchall()
        assert changes == [(-1000, 9000), (10, 10), (990, 10990)], changes
        assert ledger.execute('SELECT COUNT(*) FROM aethereco_tx_idempotency').fetchone() == (1,)
        assert ledger.execute('SELECT SUM(balance_minor) FROM aethereco_accounts').fetchone() == (20000,)
        print(core, 'cross-region pay persisted', changes, flush=True)
    call('bot/disconnect', botId=bots[1])
    wait()
    bots[1] = call('bot/spawn', serverId=server, name='PetsGuest')['botId']
    wait(45)
    counts, lines = status()
    assert len(counts) == 2, lines
    for i in range(8):
        bots.append(call('bot/spawn', serverId=server, name=f'PetsLoad{i}')['botId'])
        wait(8)
    wait(60)
    for bot in bots:
        snapshot = call('bot/snapshot', botId=bot)['snapshot']
        assert snapshot['connected'], (snapshot['name'], snapshot['disconnect_reason'])
    summary = cmd('status')
    messages = call('bot/snapshot', botId=bots[0])['snapshot']['recent_chat']
    assert any('活跃宠物: 10' in line['text'] for line in messages), summary
    print(core, 'business checks and ten client smoke passed', flush=True)


def run(core, build, plugins):
    srv = call('server/boot', core=core + ':26.3', build=str(build), plugins=plugins)['server']['server_id']
    try:
        exercise(srv, core)
    finally:
        try:
            errors = call('server/errors', serverId=srv)
            print(core, errors, flush=True)
            assert not errors['foliaViolationCount']
            assert all('HkeyPerformanceDataUtil' in e['text'] for e in errors['errors'])
        finally:
            call('server/stop', serverId=srv)


def resolve_plugin_jar(module_dir, prefix, version):
    if version:
        return (module_dir / f'{prefix}-{version}.jar').resolve(strict=True)
    matches = sorted(module_dir.glob(f'{prefix}-*.jar'))
    if not matches:
        raise FileNotFoundError(f'No {prefix}-*.jar found in {module_dir}')
    return matches[-1].resolve(strict=True)


if __name__ == '__main__':
    version = os.environ.get('AETHER_VERSION', '').strip()
    jars = [
        resolve_plugin_jar(AETHER / 'lib/aether-host/build/libs', 'AetherLib', version),
        resolve_plugin_jar(AETHER / 'plugins/economy/app/build/libs', 'AetherEconomy', version),
        resolve_plugin_jar(AETHER / 'plugins/pets/app/build/libs', 'AetherPets', version),
    ]
    spectra_env = os.environ.get('SPECTRA_BIN', '').strip()
    spectra_bin = Path(spectra_env) if spectra_env else (
        Path(shutil.which('spectra')) if shutil.which('spectra')
        else SPECTRA / ('target/release/spectra.exe' if os.name == 'nt' else 'target/release/spectra')
    )
    paper_build = int(os.environ.get('AETHER_PAPER_BUILD', '277'))
    folia_build = int(os.environ.get('AETHER_FOLIA_BUILD', '31'))
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    popen_kwargs = {'stdout': subprocess.DEVNULL, 'stderr': subprocess.DEVNULL}
    if os.name == 'nt':
        popen_kwargs['creationflags'] = subprocess.CREATE_NO_WINDOW
    daemon = subprocess.Popen([str(spectra_bin), '--root', str(SPECTRA),
                               'daemon', '--port', str(port)], **popen_kwargs)
    try:
        time.sleep(1)
        for target, number in [('paper', paper_build), ('folia', folia_build)]:
            if len(sys.argv) == 1 or target in sys.argv[1:]:
                run(target, number, [str(jar) for jar in jars])
    finally:
        daemon.terminate()
        daemon.wait()
