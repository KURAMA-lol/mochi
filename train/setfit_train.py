"""
Trains Nana's intent router with SetFit (contrastive fine-tuning of a sentence encoder, then a logistic-regression head).

Label 1 = "browser": the message needs tools (web, browser, phone, apps, files, pictures, reminders, the Nana app tour).
Label 0 = "chat":    the message is just talk (answer, explain, write, advise, feelings, short replies like "yes" or "again").

Outputs, in the folder given as argv[1]:
  body/        the fine-tuned sentence-transformers model (CI turns it into a GGUF for llama.cpp)
  head.json    the logistic-regression head, the embeddings of all training examples (so the phone can refit the head
               with the user's own corrections in milliseconds) and a few reference embeddings to check the phone's encoder
"""
import json
import random
import sys
import time

import numpy as np
from datasets import Dataset
from setfit import SetFitModel, Trainer, TrainingArguments

OUT = sys.argv[1] if len(sys.argv) > 1 else "out"
BASE = "sentence-transformers/all-MiniLM-L6-v2"
rnd = random.Random(7)

APPS = ["YouTube", "WhatsApp", "Instagram", "Chrome", "Spotify", "Telegram", "Settings", "Camera", "Gmail", "Maps", "Flipkart",
        "Amazon", "Netflix", "Play Store", "Snapchat", "Calculator", "Clock", "Photos", "Files", "Termux"]
TOPICS = ["lofi music", "cheap headphones", "iphone 15 price", "python tutorials", "weather in delhi", "ipl score today", "bitcoin price",
          "pizza places near me", "new movies this week", "jee mains result", "cricket news", "gold rate today", "best budget phone",
          "how to tie a tie", "arijit singh songs", "train timings mumbai to pune", "petrol price", "nasa news", "ps5 price in india",
          "free fire redeem codes"]
THINGS = ["a cat", "a red panda", "the taj mahal", "a sunset", "a golden retriever puppy", "mount fuji", "a sports car", "a cute anime girl",
          "a funny meme", "a mountain lake", "the eiffel tower", "a bowl of ramen"]

TOOLS = []
for a in APPS:
    TOOLS += [f"open {a}", f"{a} kholo", f"launch {a}", f"{a} khol do please", f"can you open {a} for me", f"go to {a} and check",
              f"{a} pe jao aur dekho"]
for q in TOPICS:
    TOOLS += [f"search {q} on youtube", f"google {q}", f"{q} search karo", f"find {q} online", f"look up {q}",
              f"{q} ke baare mein web pe dekho", f"search the web for {q}", f"what's the latest on {q}", f"{q} check karke batao"]
for t in THINGS:
    TOOLS += [f"send me a picture of {t}", f"find an image of {t} and send it here", f"show me a photo of {t}",
              f"{t} ki photo bhejo", f"download a picture of {t} and bring it to me", f"get me a pic of {t}"]
TOOLS += [
    "set an alarm for 6 am", "remind me in 10 minutes to drink water", "kal subah 7 baje alarm laga do", "5 minute ka timer lagao",
    "remind me to call mom at 8 pm", "yaad dilana 9 baje medicine leni hai", "set a timer for 20 minutes", "wake me up at 5:30",
    "turn on the flashlight", "volume badha do", "turn the volume down", "turn on wifi", "what are my notifications",
    "kisne message kiya", "read my last whatsapp message", "who messaged me", "take a screenshot", "scroll down", "go back",
    "tap the search button", "press home", "call mom", "dial 112", "type hello in the box and press send", "swipe left on the screen",
    "what is on my screen right now", "look at my screen and tell me what app this is", "reply to the last message saying ok",
    "send hi to rahul on whatsapp", "open the second video", "play the first result", "click the login button",
    "download this pdf https://example.com/notes.pdf", "download the apk from this link", "bring me a funny video",
    "send me the file from my downloads folder", "save this image to my phone", "find a pdf of ncert physics class 12 and send it",
    "read this link https://example.com/article and summarize", "is link ko dekho https://example.com/post", "what does this website say https://example.org",
    "watch this youtube video and tell me what it is about https://youtu.be/abc123", "summarize this page for me https://example.com",
    "check the price of this on amazon https://amzn.in/xyz", "open this url https://github.com/openai", "scrape the titles from this page",
    "log in to the website and fill the form", "sign up on this site for me", "add this to cart on flipkart", "compare prices of the phone on amazon and flipkart",
    "run ls in termux", "install the package with pip install requests", "check my git status", "run this python script", "restart the server in termux",
    "schedule a task every hour to check the price", "watch this page and tell me when it changes", "check on the download in ten minutes",
    "where is the theme setting in the app", "show me the providers page in the app", "app mein voice setting kahan hai", "take me to the memory tab",
    "show me where I can change the accent colour", "app ka personality section dikhao", "what is the weather in mumbai right now",
    "who is the current prime minister of japan", "latest news about isro", "what time does the sunset today in delhi",
    "is it raining in bangalore", "what is the dollar rate today", "who won the match yesterday", "latest iphone price in india",
    "find nearby restaurants", "navigate to the airport", "mausam kaisa hai aaj delhi mein", "aaj ka gold rate batao", "ipl ka score kya hai abhi",
    "kal ki match ka result dekho", "youtube pe arijit ke gaane chalao", "spotify pe lofi chala do", "camera kholo aur photo kheencho",
    "gallery se last photo bhejo", "calculator kholo", "wifi band karo", "bluetooth on karo", "brightness kam kar do", "do not disturb on karo",
    "open youtube and search lofi", "go to amazon and find the cheapest phone", "visit github.com and star the repo", "open instagram and check my messages",
    "use the browser to check the weather", "search it online", "go and check", "browser se dekho", "web pe dhundo", "google karo", "net pe search karo",
    "fetch a video of a cat and send it", "bring me an image from the internet", "grab a wallpaper for my phone", "get me a meme and send it",
    "check my battery and storage", "how much storage is left on my phone", "which apps are using the most battery", "clear the cache of chrome",
    "read the notification from swiggy", "open the last notification", "tap on the green button", "scroll the page and read the reviews",
    "search for the lyrics of this song online", "find the official site of the college and open it", "translate this page", "book a cab to the station",
]

CHAT = [
    "hey how are you", "hello", "hi nana", "tell me a joke", "kaisi ho", "kya haal hai", "good night", "good morning nana", "bye", "see you later",
    "what do you think about this idea", "explain photosynthesis in simple words", "physics ka formula samjhao", "what is the capital of france",
    "who are you", "what is your name", "are you real", "do you remember my name", "mujhe motivation chahiye", "i feel sad today", "i am so tired",
    "i am bored talk to me", "mera din accha tha", "aaj school mein maza aaya", "i failed my test and i feel bad", "exam ka tension ho raha hai",
    "thanks that was helpful", "thank you", "shukriya", "you are the best", "love you nana", "that was funny", "haha nice", "wow", "cool", "accha",
    "yes", "no", "ok", "okay", "haan", "nahi", "theek hai", "hmm", "sure", "maybe later", "go on", "continue", "again", "send again", "once more",
    "do it again", "same again please", "one more time", "send again", "send it again", "send that again", "send once more", "again send", "try again", "show it again", "phir se", "dobara", "dobara bhejo", "phir se bhejo", "ek aur bhejo", "send another one", "more", "next", "and then", "really", "why", "how come", "what do you mean",
    "no need to use the browser anymore", "stop browsing", "just answer from your own knowledge", "this is not a browser task", "browser mat kholo",
    "bas baat karo", "i just wanted to chat", "don't open anything", "why did you open that", "kuch mat kholo", "ruk jao", "stop it", "cancel that",
    "write a short poem about rain", "write a story about a robot who loves tea", "write a python function that sorts a list", "explain how this code works",
    "why did that fail", "what does this error mean", "add a feature to the app idea", "how do i learn programming", "give me a study plan for tomorrow",
    "summarize what we talked about", "what should i eat today", "suggest a name for my bot", "help me write an email to my teacher", "rewrite this sentence nicely",
    "translate good morning to hindi", "what is the meaning of serendipity", "what is 15 percent of 240", "solve x squared minus 5x plus 6 equals 0",
    "explain newton's third law", "difference between list and tuple in python", "what is a black hole", "how does wifi work", "why is the sky blue",
    "tell me about the roman empire", "who was albert einstein", "what is machine learning", "explain recursion like i am five", "what is the speed of light",
    "give me a motivational quote", "what is your favourite colour", "do you like music", "what do you do when i am not here", "can you sing", "tell me a riddle",
    "i want to talk about something", "can i ask you something", "i have a doubt in maths", "mujhe ek idea aaya hai", "tum kya kar sakti ho", "what can you do",
    "kya tum meri baat samajh rahi ho", "you did not understand me", "that is not what i asked", "wrong answer", "you are too slow", "galat samjhi tum",
    "i said something else", "tum kuch aur kar rahi ho", "why are you so dumb", "pagal ho kya", "chup ho jao", "be quiet", "speak slower",
    "can you explain that again", "what did you just say", "repeat that", "say it shorter", "make it longer", "make it funnier", "use simpler words",
    "i wanted to ask something related to our earlier work", "let us plan the weekend", "give me tips to focus while studying", "how do i sleep better",
    "what is the best way to revise for boards", "mujhe class 12 ke liye tips do", "cbse ka syllabus kaisa hota hai", "career advice do mujhe",
    "should i learn java or kotlin", "what is a good name for a cat", "tell me something interesting", "fun fact batao", "ek kahani sunao", "gaana gao",
    "pretend you are a pirate", "roleplay as my teacher", "let us play a word game", "guess what i am thinking", "20 questions", "tic tac toe",
    "ye code kaise kaam karta hai", "is function ka time complexity kya hai", "bug kaise dhundte hain", "git kya hota hai", "api kya hoti hai",
    "mera dost naraz hai kya karun", "i had a fight with my friend", "i miss my old school", "i am nervous about tomorrow", "i am proud of myself",
    "what is the difference between weather and climate", "how many planets are there", "why do we dream", "is pluto a planet", "kya chand pe pani hai",
]
for g in ["nana", "bro", "yaar", "dost", "didi"]:
    CHAT += [f"hey {g}", f"kya kar rahi ho {g}", f"{g} i am back", f"{g} tell me something nice", f"thank you {g}", f"{g} ek joke sunao"]

HELD = [
    ("open whatsapp and send good night to riya", 1), ("youtube pe study music chalao", 1), ("find a picture of a tiger and send it", 1),
    ("remind me to drink water every hour", 1), ("what is the weather today in kolkata", 1), ("download this file https://a.com/x.zip", 1),
    ("read the article at https://news.com/a/1", 1), ("scroll down and tap the first link", 1), ("amazon pe airpods ka price dekho", 1),
    ("set an alarm for 7 tomorrow", 1), ("take a screenshot and tell me what you see", 1), ("show me the voice settings in the app", 1),
    ("get me a funny video from the internet", 1), ("check who messaged me on telegram", 1), ("latest cricket score please", 1),
    ("how are you feeling today", 0), ("explain what a variable is", 0), ("i am sad because of exams", 0), ("write a poem about my cat", 0),
    ("thanks nana you are sweet", 0), ("what is the capital of japan", 0), ("send that again please", 0), ("yes please", 0), ("tum kaisi ho", 0),
    ("why are you so slow", 0), ("you did something i did not ask", 0), ("difference between rain and drizzle", 0), ("good night", 0),
    ("give me a tip to remember formulas", 0), ("what do you think about pineapple on pizza", 0),
]
held_texts = {t for t, _ in HELD}

texts, labels = [], []
seen = set()
for t in TOOLS:
    k = t.lower().strip()
    if k not in seen and k not in held_texts:
        seen.add(k); texts.append(t); labels.append(1)
for t in CHAT:
    k = t.lower().strip()
    if k not in seen and k not in held_texts:
        seen.add(k); texts.append(t); labels.append(0)
idx = list(range(len(texts)))
rnd.shuffle(idx)
texts = [texts[i] for i in idx]
labels = [labels[i] for i in idx]
print("examples:", len(texts), "browser:", sum(labels), "chat:", len(labels) - sum(labels), flush=True)

t0 = time.time()
model = SetFitModel.from_pretrained(BASE)
args = TrainingArguments(batch_size=32, num_epochs=1, num_iterations=10, show_progress_bar=False, seed=7)
trainer = Trainer(model=model, args=args, train_dataset=Dataset.from_dict({"text": texts, "label": labels}))
trainer.train()
print("trained in %.0fs" % (time.time() - t0), flush=True)

pred = model.predict([t for t, _ in HELD])
pred = [int(p) for p in pred]
acc = sum(1 for p, (_, y) in zip(pred, HELD) if p == y) / len(HELD)
print("held-out accuracy: %.2f" % acc, flush=True)
for p, (t, y) in zip(pred, HELD):
    if p != y:
        print("  MISS:", t, "->", p, "expected", y)

model.model_body.save(OUT + "/body")
emb = np.asarray(model.model_body.encode(texts, normalize_embeddings=True, batch_size=64), dtype=np.float32)
head = model.model_head
w = head.coef_[0].astype(np.float32)
b = float(head.intercept_[0])
ptexts = ["open youtube and search lofi", "tell me a joke", "send me a picture of a cat", "kaisi ho", "remind me in 10 minutes"]
pemb = np.asarray(model.model_body.encode(ptexts, normalize_embeddings=True), dtype=np.float32)
json.dump({
    "built": time.strftime("%Y-%m-%d %H:%M:%S"), "base": BASE, "dim": int(emb.shape[1]), "heldout": acc,
    "w": [round(float(x), 5) for x in w], "b": round(b, 5),
    "y": labels, "emb": [[round(float(x), 4) for x in row] for row in emb],
    "parity": {"texts": ptexts, "emb": [[round(float(x), 4) for x in row] for row in pemb]},
}, open(OUT + "/head.json", "w"))
print("saved", OUT, flush=True)
