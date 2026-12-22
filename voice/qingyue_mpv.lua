-- 清月一起看：mpv 端脚本
-- 每秒截图到 frame.jpg，写 status.json，并执行 cmd.txt 里的指令
local mp = require 'mp'

-- 状态目录：优先取 --script-opts=qingyue_out=...，否则用脚本自身目录
local outdir = mp.get_opt('qingyue_out')
if outdir == nil or outdir == '' then
    outdir = mp.get_script_directory() or '.'
end
local outdir = tostring(outdir):gsub('\\', '/')
outdir = outdir:gsub('/+$', '')

-- 截图序号：画面每次更新 +1，网页靠它判断要不要重新拉图
local frameNo = 0

-- 覆盖写文本文件
local function write_file(name, content)
    local f = io.open(outdir .. '/' .. name, 'w')
    if f ~= nil then
        f:write(content)
        f:close()
    end
end

-- 简单 JSON 字符串转义
local function json_str(s)
    if s == nil then
        return 'null'
    end
    s = tostring(s)
    s = s:gsub('\\', '\\\\')
    s = s:gsub('"', '\\"')
    s = s:gsub('\n', '\\n')
    s = s:gsub('\r', '\\r')
    s = s:gsub('\t', '\\t')
    return '"' .. s .. '"'
end

-- 数字保留两位小数，取不到时输出 null
local function json_num(v)
    if v == nil then
        return 'null'
    end
    local ok, s = pcall(string.format, '%.2f', v)
    if not ok or s == nil then
        return 'null'
    end
    return s
end

local function write_status()
    local pos = mp.get_property_number('time-pos')
    local dur = mp.get_property_number('duration')
    local paused = mp.get_property_bool('pause', false)
    local fname = mp.get_property('filename')
    local title = mp.get_property('media-title')

    local parts = {}
    parts[#parts + 1] = '{"time": ' .. json_num(pos)
    parts[#parts + 1] = ', "duration": ' .. json_num(dur)
    parts[#parts + 1] = ', "paused": ' .. (paused and 'true' or 'false')
    parts[#parts + 1] = ', "file": ' .. json_str(fname)
    parts[#parts + 1] = ', "title": ' .. json_str(title)
    parts[#parts + 1] = ', "frame": ' .. frameNo
    parts[#parts + 1] = '}'
    write_file('status.json', table.concat(parts))
end

local function run_cmd(line)
    local cmd, rest = line:match('^%s*(%S+)%s*(.-)%s*$')
    if cmd == nil then
        return
    end
    if cmd == 'pause' then
        mp.set_property_bool('pause', true)
    elseif cmd == 'play' then
        mp.set_property_bool('pause', false)
    elseif cmd == 'seek' then
        local n = tonumber(rest) or 0
        mp.commandv('seek', tostring(n), 'absolute')
    elseif cmd == 'quit' then
        mp.commandv('quit')
    end
end

local function handle_cmd()
    local f = io.open(outdir .. '/cmd.txt', 'r')
    if f == nil then
        return
    end
    local lines = {}
    for line in f:lines() do
        if line ~= '' then
            lines[#lines + 1] = line
        end
    end
    f:close()
    if #lines == 0 then
        return
    end
    -- 先清空再执行，避免 quit 之类被重复执行
    write_file('cmd.txt', '')
    for _, line in ipairs(lines) do
        run_cmd(line)
    end
end

-- 帧率：--script-opts=qingyue_fps=12 可调，默认 8 帧/秒（网页用 MJPEG 流接收，帧率高一点更跟手）
local fps = tonumber(mp.get_opt('qingyue_fps') or '') or 8
fps = math.max(1, math.min(20, fps))
local interval = 1.0 / fps

-- 截图序号在上面已声明（write_status 会用到）

local lastPos = nil

local function tick()
    local pos = mp.get_property_number('time-pos')
    local paused = mp.get_property_bool('pause', false)
    -- 暂停且时间没动就别重复截图，省 CPU
    if (not paused) or pos ~= lastPos then
        -- 'subtitles' 会把 mpv 正在显示的字幕一起烧进画面，网页上就不会只看到画面没有字幕
        local ok = pcall(mp.command_native, { 'screenshot-to-file', outdir .. '/frame.jpg', 'subtitles' })
        if not ok then
            ok = pcall(mp.command_native, { 'screenshot-to-file', outdir .. '/frame.jpg', 'video' })
        end
        if ok then
            frameNo = frameNo + 1
            lastPos = pos
        end
    end
    pcall(write_status)
    pcall(handle_cmd)
end

mp.add_periodic_timer(interval, tick)
