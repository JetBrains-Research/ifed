import os
import sys

# --import-mode=importlib keeps this directory off sys.path, so siblings need it added by hand
sys.path.append(os.path.dirname(__file__))
